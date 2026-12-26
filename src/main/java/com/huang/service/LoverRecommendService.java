package com.huang.service;

import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 恋爱对象推荐服务
 * 流程：用户提问 → 向量检索匹配候选人 → 交给大模型输出推荐结果 + 匹配理由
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

    @Resource
    private VectorStore loveAppVectorStore;

    private final ChatClient chatClient;

    public LoverRecommendService(ChatModel dashscopeChatModel) {
        this.chatClient = ChatClient.builder(dashscopeChatModel).build();
    }

    /**
     * 向量检索匹配候选人（可单独调用，便于观察检索到了谁）
     */
    public List<Document> searchCandidates(String question) {
        return loveAppVectorStore.similaritySearch(
                SearchRequest.builder().query(question).topK(3).build());
    }

    /**
     * RAG 推荐：检索候选人资料 → 拼接上下文 → 大模型输出推荐 + 匹配理由
     */
    public String recommend(String question) {
        // 1. 向量检索，找出最匹配的候选人资料片段
        List<Document> candidates = searchCandidates(question);
        log.info("检索到 {} 位候选人资料", candidates.size());

        // 2. 拼接检索结果作为上下文
        String context = candidates.stream()
                .map(Document::getFormattedContent)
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
