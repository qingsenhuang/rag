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

    public LongTermMemoryService(UserLongMemoryRepository repository,
                                 EmbeddingModel embeddingModel,
                                 ChatModel dashscopeChatModel,
                                 @Value("classpath:prompts/long-memory-extract.st") Resource extractPromptResource,
                                 @Value("${app.memory.long-term.enabled:true}") boolean enabled,
                                 @Value("${app.memory.long-term.top-k:5}") int topK,
                                 @Value("${app.memory.long-term.similarity-threshold:0.35}") double similarityThreshold,
                                 @Value("${app.memory.long-term.max-extract:3}") int maxExtract) {
        this.repository = repository;
        this.embeddingModel = embeddingModel;
        this.extractChatClient = ChatClient.builder(dashscopeChatModel).build();
        this.extractPromptTemplate = readResource(extractPromptResource);
        this.enabled = enabled;
        this.topK = topK;
        this.similarityThreshold = similarityThreshold;
        this.maxExtract = maxExtract;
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
     * 从一轮对话中抽取长期记忆并写入
     *
     * @param userId            用户标识
     * @param identityStatus    当前身份（可为空）
     * @param chatId            来源会话
     * @param userMessage       用户消息
     * @param assistantMessage  助手回复
     * @return 实际写入/更新的记忆条数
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
            String prompt = buildExtractPrompt(identityStatus, userMessage, assistantMessage);
            String rawResult = extractChatClient.prompt().user(prompt).call().content();
            log.info("[长期记忆] 抽取模型原始返回: {}", rawResult);
            List<MemoryFact> facts = parseFacts(rawResult);
            if (facts.isEmpty()) {
                log.info("[长期记忆] 本轮未抽取到可长期保存的事实：userId={}，chatId={}", userId, chatId);
                return 0;
            }
            int saved = 0;
            for (MemoryFact fact : facts) {
                try {
                    float[] embedding = embeddingModel.embed(fact.content());
                    String hash = DigestUtil.sha256Hex(fact.content().trim());
                    String metadata = JSONUtil.toJsonStr(Map.of(
                            "source", "chat",
                            "chatId", chatId == null ? "" : chatId));
                    UserLongMemory memory = UserLongMemory.builder()
                            .userId(userId)
                            .identityStatus(identityStatus)
                            .category(fact.category())
                            .content(fact.content())
                            .contentHash(hash)
                            .sourceChatId(chatId)
                            .importance(clampImportance(fact.importance()))
                            .metadata(metadata)
                            .status("active")
                            .build();
                    repository.upsert(memory, embedding);
                    saved++;
                } catch (Exception e) {
                    // 单条记忆失败不影响其他记忆写入
                    log.error("[长期记忆] 单条记忆写入失败，content={}: {}", fact.content(), e.getMessage(), e);
                }
            }
            log.info("[长期记忆] 本轮抽取 {} 条事实，成功写入/更新 {} 条：userId={}，chatId={}",
                    facts.size(), saved, userId, chatId);
            return saved;
        } catch (Exception e) {
            log.error("[长期记忆] 抽取或写入失败: {}", e.getMessage(), e);
            return 0;
        }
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
     * 渲染长期记忆抽取 Prompt 模板
     */
    private String buildExtractPrompt(String identityStatus, String userMessage, String assistantMessage) {
        return extractPromptTemplate
                .replace("{maxExtract}", String.valueOf(maxExtract))
                .replace("{identityStatus}", identityStatus == null || identityStatus.isBlank() ? "未知" : identityStatus)
                .replace("{userMessage}", userMessage)
                .replace("{assistantMessage}", assistantMessage);
    }

    /**
     * 解析模型返回的 JSON 数组，兼容模型输出带 ```json 代码块或前后说明文字的情况
     */
    private List<MemoryFact> parseFacts(String rawResult) {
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
        List<MemoryFact> facts = new ArrayList<>();
        try {
            JSONArray array = JSONUtil.parseArray(jsonArrayText);
            for (int i = 0; i < array.size() && facts.size() < maxExtract; i++) {
                JSONObject item = array.getJSONObject(i);
                if (item == null) {
                    continue;
                }
                String content = item.getStr("content");
                if (content == null || content.isBlank()) {
                    continue;
                }
                String category = item.getStr("category");
                Object importanceValue = item.get("importance");
                int importance = importanceValue instanceof Number number ? number.intValue() : 3;
                facts.add(new MemoryFact(
                        category == null || category.isBlank() ? "重要信息" : category.trim(),
                        content.trim(),
                        importance));
            }
        } catch (Exception e) {
            log.error("[长期记忆] 解析模型返回 JSON 失败: {}，原始内容: {}", e.getMessage(), rawResult);
            return List.of();
        }
        return facts;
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
     * 抽取出的单条记忆事实
     */
    private record MemoryFact(String category, String content, int importance) {
    }
}
