package com.huang.aiagent.service;

import com.huang.aiagent.mysql.MysqlCandidateRepository;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 恋爱对象推荐服务
 * 流程：用户提问 → 查询 MySQL candidate_info 匹配候选人 → 交给大模型输出推荐结果 + 匹配理由
 */
@Service
@Slf4j
public class LoverRecommendService {

    private static final String RECOMMEND_SYSTEM_PROMPT = """
            你是恋爱对象推荐助手。请严格根据提供的候选人资料进行推荐，不要编造资料之外的信息。
            输出要求：
            1. 推荐最匹配的 1~3 位候选人，并说明推荐顺序；
            2. 每位候选人给出匹配理由，理由必须引用其资料中的具体信息（性格、爱好、作息、感情观等）；
            3. 如果资料不足以判断，请明确说明，并给出还需要了解的问题。
            """;

    // 候选人结构化数据统一来自 MySQL candidate_info 表（原 VectorStore 向量检索写法已切换为 MySQL 查询）
    @Resource
    private MysqlCandidateRepository mysqlCandidateRepository;

    private final ChatClient chatClient;

    public LoverRecommendService(ChatModel dashscopeChatModel) {
        this.chatClient = ChatClient.builder(dashscopeChatModel).build();
    }

    /**
     * 关键词匹配候选人（可单独调用，便于观察检索到了谁）；
     * 关键词未命中时兜底取候选人列表，交给大模型自行判断
     */
    public List<Document> searchCandidates(String question) {
        long start = System.currentTimeMillis();
        List<Document> candidates = mysqlCandidateRepository.searchByKeyword(question, 5);
        String source = "mysql-candidate-keyword";
        if (candidates.isEmpty()) {
            candidates = mysqlCandidateRepository.listCandidates(10);
            source = "mysql-candidate-list";
        }
        log.info("[推荐] 候选人检索完成：数据源={}，候选人数={}，耗时={} ms，姓名={}",
                source, candidates.size(), System.currentTimeMillis() - start,
                candidates.stream()
                        .map(document -> String.valueOf(document.getMetadata().getOrDefault("name", "")))
                        .collect(Collectors.joining("、")));
        return candidates;
    }

    /**
     * RAG 推荐：检索候选人资料 → 拼接上下文 → 大模型输出推荐 + 匹配理由
     */
    public String recommend(String question) {
        // 1. 查询 MySQL candidate_info，找出符合需求的候选人资料
        List<Document> candidates = searchCandidates(question);
        log.info("检索到 {} 位候选人资料", candidates.size());
        if (candidates.isEmpty()) {
            log.warn("[推荐] MySQL candidate_info 未取到任何候选资料，将直接交给大模型说明资料不足");
        }

        // 2. 拼接检索结果作为上下文
        String context = candidates.stream()
                .map(Document::getText)
                .collect(Collectors.joining("\n\n"));

        // 3. 交给大模型生成推荐结果 + 匹配理由
        String userPrompt = "候选人资料如下：\n" + context
                + "\n\n我的需求：" + question
                + "\n请给出推荐结果和匹配理由。";
        String content = chatClient.prompt()
                .system(RECOMMEND_SYSTEM_PROMPT)
                .user(userPrompt)
                .call()
                .content();
        log.info("recommend content: {}", content);
        return content;
    }
}
