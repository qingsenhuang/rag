package com.huang.aiagent.rag;

import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RAG Advisor 配置
 * PG 知识库问答 Advisor（QuestionAnswerAdvisor）与带引用标注的 RAG Advisor 并存，
 * 分别在不同方法/接口中使用；不要在同一个请求里同时挂载两个检索型 Advisor，
 * 否则会对 PG 做两次向量检索并注入两份重复上下文。
 */
@Configuration
public class LoveAppRagCitationAdvisorConfig {

    /**
     * PG 知识库问答 Advisor（原 new QuestionAnswerAdvisor(vectorStore) 的 Bean 化写法）
     */
    @Bean
    public Advisor loveAppQuestionAnswerAdvisor(VectorStore vectorStore) {
        return QuestionAnswerAdvisor.builder(vectorStore)
                .searchRequest(SearchRequest.builder().topK(5).build())
                .build();
    }

    /**
     * 暴露带引用标注的 RAG Advisor Bean，供 LoveApp 通过 @Resource 按名称注入
     */
    @Bean
    public Advisor loveAppRagCitationAdvisor(VectorStore vectorStore) {
        return LoveAppRagCitationAdvisorFactory.createCitationAdvisor(vectorStore);
    }
}
