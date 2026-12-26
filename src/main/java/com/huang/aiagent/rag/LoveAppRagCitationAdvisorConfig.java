package com.huang.aiagent.rag;

import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 带引用标注的 RAG Advisor 配置
 */
@Configuration
public class LoveAppRagCitationAdvisorConfig {

    /**
     * 暴露带引用标注的 RAG Advisor Bean，供 LoveApp 通过 @Resource 按名称注入
     */
    @Bean
    public Advisor loveAppRagCitationAdvisor(VectorStore vectorStore) {
        return LoveAppRagCitationAdvisorFactory.createCitationAdvisor(vectorStore);
    }
}
