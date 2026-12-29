package com.huang.aiagent.chatmemory.longterm;

import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 用户长期记忆服务
 * 负责：对话前按用户问题向量召回长期记忆；对话后从对话中抽取事实并向量化写入 user_long_memory 表；
 * 身份切换时归档旧身份记忆
 */
@Service
@Slf4j
public class LongTermMemoryService {

    private final UserLongMemoryRepository repository;
    private final EmbeddingModel embeddingModel;
    private final ChatClient extractChatClient;
    private final String extractPromptTemplate;
    private final boolean enabled;
    private final int topK;
    private final double similarityThreshold;
    private final int maxExtract;
    // 冲突处理时召回的已有记忆候选条数与相似度阈值
    private final int conflictCandidateTopK;
    private final double conflictCandidateThreshold;

    public LongTermMemoryService(UserLongMemoryRepository repository,
                                 EmbeddingModel embeddingModel,
                                 ChatModel dashscopeChatModel,
                                 @Value("classpath:prompts/long-memory-extract.st") Resource extractPromptResource,
                                 @Value("${app.memory.long-term.enabled:true}") boolean enabled,
                                 @Value("${app.memory.long-term.top-k:5}") int topK,
                                 @Value("${app.memory.long-term.similarity-threshold:0.35}") double similarityThreshold,
                                 @Value("${app.memory.long-term.max-extract:3}") int maxExtract,
                                 @Value("${app.memory.long-term.conflict-candidate-top-k:8}") int conflictCandidateTopK,
                                 @Value("${app.memory.long-term.conflict-candidate-threshold:0.2}") double conflictCandidateThreshold) {
        this.repository = repository;
        this.embeddingModel = embeddingModel;
        this.extractChatClient = ChatClient.builder(dashscopeChatModel).build();
        this.extractPromptTemplate = readResource(extractPromptResource);
        this.enabled = enabled;
        this.topK = topK;
        this.similarityThreshold = similarityThreshold;
        this.maxExtract = maxExtract;
        this.conflictCandidateTopK = conflictCandidateTopK;
        this.conflictCandidateThreshold = conflictCandidateThreshold;
    }

    /**
     * 召回与当前问题相关的长期记忆内容
     *
     * @param userId         用户标识
     * @param identityStatus 当前身份（可为空）
     * @param query          用户本次提问
     * @return 长期记忆内容列表（按相似度从高到低），未启用或未命中时返回空列表
     */
    public List<String> retrieve(String userId, String identityStatus, String query) {
        if (!enabled || userId == null || userId.isBlank() || query == null || query.isBlank()) {
            log.info("[长期记忆] 跳过召回：enabled={}，userId={}，query是否为空={}", enabled, userId, query == null || query.isBlank());
            return List.of();
        }
        try {
            float[] queryEmbedding = embeddingModel.embed(query);
            List<UserLongMemoryRepository.MemoryHit> hits =
                    repository.search(userId, identityStatus, queryEmbedding, topK, similarityThreshold);
            if (hits.isEmpty()) {
                log.info("[长期记忆] 未命中长期记忆：userId={}，identity={}", userId, identityStatus);
                return List.of();
            }
            // 召回命中后累加访问次数与最近访问时间，供后续时间衰减/频次排序
            List<Long> hitIds = hits.stream().map(hit -> hit.memory().id()).toList();
            repository.incrementAccess(hitIds);
            List<String> contents = hits.stream().map(hit -> hit.memory().content()).toList();
            log.info("[长期记忆] 召回成功：userId={}，命中 {} 条，内容={}", userId, contents.size(), contents);
            return contents;
        } catch (Exception e) {
            // 长期记忆属于增强能力，召回失败不影响正常对话
            log.error("[长期记忆] 召回失败，将跳过长期记忆: {}", e.getMessage(), e);
            return List.of();
        }
    }

    /**
     * 从一轮对话中抽取长期记忆并写入（带冲突处理：先召回相关已有记忆，由模型决定 ADD/UPDATE/DELETE）
     *
     * @param userId            用户标识
     * @param identityStatus    当前身份（可为空）
     * @param chatId            来源会话
     * @param userMessage       用户消息
     * @param assistantMessage  助手回复
     * @return 实际写入/更新/失效的记忆条数
     */
    public int remember(String userId, String identityStatus, String chatId,
                        String userMessage, String assistantMessage) {
        if (!enabled || userId == null || userId.isBlank()
                || userMessage == null || userMessage.isBlank()
                || assistantMessage == null || assistantMessage.isBlank()) {
            log.info("[长期记忆] 跳过抽取：enabled={}，userId={}", enabled, userId);
            return 0;
        }
        try {
            // 冲突处理第一步：召回与当前用户消息相关的已有记忆，作为模型判断新增/更新/删除的依据
            List<UserLongMemory> candidates = retrieveConflictCandidates(userId, identityStatus, userMessage);
            String prompt = buildExtractPrompt(identityStatus, candidates, userMessage, assistantMessage);
            String rawResult = extractChatClient.prompt().user(prompt).call().content();
            log.info("[长期记忆] 抽取模型原始返回: {}", rawResult);
            List<MemoryOperation> operations = parseOperations(rawResult);
            if (operations.isEmpty()) {
                log.info("[长期记忆] 本轮无新增/更新/删除操作：userId={}，chatId={}", userId, chatId);
                return 0;
            }
            int changed = 0;
            int failed = 0;
            for (MemoryOperation operation : operations) {
                try {
                    if (applyOperation(operation, userId, identityStatus, chatId)) {
                        changed++;
                    }
                } catch (Exception e) {
                    // 单条记忆操作失败不影响其他记忆处理
                    failed++;
                    log.error("[长期记忆] 单条记忆操作失败，op={}，targetId={}，content={}: {}",
                            operation.op(), operation.targetId(), operation.content(), e.getMessage(), e);
                }
            }
            log.info("[长期记忆] 本轮解析 {} 条操作，成功 {} 条，失败 {} 条：userId={}，chatId={}",
                    operations.size(), changed, failed, userId, chatId);
            // 所有操作都失败时抛出异常，让任务队列按策略重试；部分成功时不再整轮重试，避免重复写入
            if (changed == 0 && failed > 0) {
                throw new IllegalStateException("长期记忆操作全部失败");
            }
            return changed;
        } catch (RuntimeException e) {
            // 抽取或写入失败向上抛出，由异步任务 Worker 记录错误并按退避策略重试
            log.error("[长期记忆] 抽取或写入失败: {}", e.getMessage(), e);
            throw e;
        } catch (Exception e) {
            log.error("[长期记忆] 抽取或写入失败: {}", e.getMessage(), e);
            throw new IllegalStateException("长期记忆抽取或写入失败", e);
        }
    }

    /**
     * 召回与当前用户消息相关的已有记忆，作为冲突处理候选
     */
    private List<UserLongMemory> retrieveConflictCandidates(String userId, String identityStatus, String userMessage) {
        try {
            float[] queryEmbedding = embeddingModel.embed(userMessage);
            List<UserLongMemoryRepository.MemoryHit> hits = repository.search(
                    userId, identityStatus, queryEmbedding, conflictCandidateTopK, conflictCandidateThreshold);
            return hits.stream().map(UserLongMemoryRepository.MemoryHit::memory).toList();
        } catch (Exception e) {
            // 候选记忆召回失败不阻塞新记忆写入：降级为无已有记忆，仅执行新增
            log.warn("[长期记忆] 冲突候选记忆召回失败，降级为无已有记忆继续抽取: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 执行模型给出的单条记忆操作：ADD 新增、UPDATE 更新、DELETE 标记失效
     */
    private boolean applyOperation(MemoryOperation operation, String userId, String identityStatus, String chatId) {
        switch (operation.op()) {
            case "ADD": {
                float[] embedding = embeddingModel.embed(operation.content());
                String hash = DigestUtil.sha256Hex(operation.content());
                return addMemory(userId, identityStatus, chatId, operation, embedding, hash);
            }
            case "UPDATE": {
                float[] embedding = embeddingModel.embed(operation.content());
                String hash = DigestUtil.sha256Hex(operation.content());
                try {
                    int updated = repository.updateById(operation.targetId(), userId, operation.category(),
                            operation.content(), hash, embedding, operation.importance(), chatId);
                    if (updated > 0) {
                        return true;
                    }
                    log.warn("[长期记忆] UPDATE 目标不存在或不属于当前用户，降级为 ADD：targetId={}，userId={}",
                            operation.targetId(), userId);
                    return addMemory(userId, identityStatus, chatId, operation, embedding, hash);
                } catch (DataIntegrityViolationException e) {
                    // 更新后的内容哈希与另一条记忆重复：先失效旧记忆，再按新增写入
                    log.warn("[长期记忆] UPDATE 内容与其他记忆冲突，改为失效旧记忆后新增：targetId={}，原因={}",
                            operation.targetId(), e.getMessage());
                    repository.invalidateByIdAndUser(operation.targetId(), userId);
                    return addMemory(userId, identityStatus, chatId, operation, embedding, hash);
                }
            }
            case "DELETE": {
                int updated = repository.invalidateByIdAndUser(operation.targetId(), userId);
                if (updated == 0) {
                    log.warn("[长期记忆] DELETE 目标不存在、不属于当前用户或已失效：targetId={}，userId={}",
                            operation.targetId(), userId);
                    return false;
                }
                return true;
            }
            default:
                return false;
        }
    }

    /**
     * 新增一条长期记忆（按 user_id + content_hash 去重）
     */
    private boolean addMemory(String userId, String identityStatus, String chatId,
                              MemoryOperation operation, float[] embedding, String hash) {
        String metadata = JSONUtil.toJsonStr(Map.of(
                "source", "chat",
                "chatId", chatId == null ? "" : chatId));
        UserLongMemory memory = UserLongMemory.builder()
                .userId(userId)
                .identityStatus(identityStatus)
                .category(operation.category())
                .content(operation.content())
                .contentHash(hash)
                .sourceChatId(chatId)
                .importance(operation.importance())
                .metadata(metadata)
                .status("active")
                .build();
        repository.upsert(memory, embedding);
        return true;
    }

    /**
     * 身份切换时归档旧身份下仍然有效的长期记忆（保留可追溯，不再参与召回）
     */
    public int archiveOldIdentity(String userId, String oldIdentityStatus) {
        if (!enabled || userId == null || userId.isBlank()
                || oldIdentityStatus == null || oldIdentityStatus.isBlank()) {
            return 0;
        }
        try {
            return repository.archiveByStatus(userId, oldIdentityStatus);
        } catch (Exception e) {
            log.error("[长期记忆] 归档旧身份记忆失败: {}", e.getMessage(), e);
            return 0;
        }
    }

    /**
     * 查询某个用户的全部长期记忆（供调试接口使用）
     */
    public List<UserLongMemory> listByUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        return repository.listByUser(userId);
    }

    /**
     * 渲染长期记忆抽取 Prompt 模板（带已有相关记忆列表，供模型判断新增/更新/删除）
     */
    private String buildExtractPrompt(String identityStatus, List<UserLongMemory> candidates,
                                      String userMessage, String assistantMessage) {
        return extractPromptTemplate
                .replace("{maxExtract}", String.valueOf(maxExtract))
                .replace("{identityStatus}", identityStatus == null || identityStatus.isBlank() ? "未知" : identityStatus)
                .replace("{existingMemories}", formatCandidates(candidates))
                .replace("{userMessage}", userMessage)
                .replace("{assistantMessage}", assistantMessage);
    }

    /**
     * 格式化已有相关记忆为 Prompt 文本
     */
    private String formatCandidates(List<UserLongMemory> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return "（无相关已有记忆）";
        }
        StringBuilder sb = new StringBuilder();
        for (UserLongMemory memory : candidates) {
            sb.append("[id=").append(memory.id()).append("] 分类=").append(memory.category())
                    .append(" | 重要度=").append(memory.importance())
                    .append(" | 内容=").append(memory.content()).append('\n');
        }
        return sb.toString();
    }

    /**
     * 解析模型返回的 JSON 数组，兼容模型输出带 ```json 代码块或前后说明文字的情况
     * 操作类型：ADD/UPDATE/DELETE；缺少 op 字段时兼容旧格式按 ADD 处理
     */
    private List<MemoryOperation> parseOperations(String rawResult) {
        if (rawResult == null || rawResult.isBlank()) {
            return List.of();
        }
        int start = rawResult.indexOf('[');
        int end = rawResult.lastIndexOf(']');
        if (start < 0 || end <= start) {
            log.warn("[长期记忆] 模型返回中未找到 JSON 数组: {}", rawResult);
            return List.of();
        }
        String jsonArrayText = rawResult.substring(start, end + 1);
        List<MemoryOperation> operations = new ArrayList<>();
        try {
            JSONArray array = JSONUtil.parseArray(jsonArrayText);
            for (int i = 0; i < array.size() && operations.size() < maxExtract; i++) {
                JSONObject item = array.getJSONObject(i);
                if (item == null) {
                    continue;
                }
                String opRaw = item.getStr("op");
                String op = (opRaw == null || opRaw.isBlank()) ? "ADD" : opRaw.trim().toUpperCase();
                if ("NOOP".equals(op)) {
                    continue;
                }
                if (!"ADD".equals(op) && !"UPDATE".equals(op) && !"DELETE".equals(op)) {
                    log.warn("[长期记忆] 忽略未知操作类型: {}，原始项: {}", op, item);
                    continue;
                }
                Long targetId = parseTargetId(item);
                String content = item.getStr("content");
                if (("ADD".equals(op) || "UPDATE".equals(op)) && (content == null || content.isBlank())) {
                    continue;
                }
                if (("UPDATE".equals(op) || "DELETE".equals(op)) && targetId == null) {
                    if ("UPDATE".equals(op)) {
                        // UPDATE 缺少目标编号时降级为 ADD，避免丢失新事实
                        op = "ADD";
                    } else {
                        log.warn("[长期记忆] DELETE 缺少 targetId，忽略该项: {}", item);
                        continue;
                    }
                }
                String category = item.getStr("category");
                Object importanceValue = item.get("importance");
                int importance = importanceValue instanceof Number number ? number.intValue() : 3;
                operations.add(new MemoryOperation(
                        op,
                        targetId,
                        category == null || category.isBlank() ? "重要信息" : category.trim(),
                        content == null ? null : content.trim(),
                        clampImportance(importance)));
            }
        } catch (Exception e) {
            log.error("[长期记忆] 解析模型返回 JSON 失败: {}，原始内容: {}", e.getMessage(), rawResult);
            return List.of();
        }
        return operations;
    }

    /**
     * 解析 targetId，兼容数字和数字字符串，非法值返回 null
     */
    private Long parseTargetId(JSONObject item) {
        Object value = item.get("targetId");
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            log.warn("[长期记忆] 无法解析 targetId: {}", value);
            return null;
        }
    }

    private int clampImportance(int importance) {
        return Math.max(1, Math.min(5, importance));
    }

    private static String readResource(Resource resource) {
        try {
            return resource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("加载长期记忆抽取 Prompt 失败: " + resource.getDescription(), e);
        }
    }

    /**
     * 抽取模型给出的一条记忆操作
     * op 取值：ADD 新增、UPDATE 更新已有记忆、DELETE 失效已有记忆
     */
    private record MemoryOperation(String op, Long targetId, String category, String content, int importance) {
    }
}
