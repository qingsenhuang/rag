package com.huang.aiagent.rag;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.rag.DashScopeDocumentRetriever;
import com.alibaba.cloud.ai.dashscope.rag.DashScopeDocumentRetrieverOptions;
import lombok.extern.slf4j.Slf4j;
//import org.springframework.ai.chat.client.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@Slf4j
class LoveAppRagCloudAdvisorConfig {

    @Value("${spring.ai.dashscope.api-key}")
    private String dashScopeApiKey;

    /**
     * 配置 AI恋爱应用助手的 RAG Advisor
     * @return
     */
    @Bean
    public Advisor loveAppRagCloudAdvisor() {
        // 配置 DashScope API 客户端
        // 原 M6 写法（已注释保留）：DashScopeApi dashScopeApi = new DashScopeApi(dashScopeApiKey);
        DashScopeApi dashScopeApi = DashScopeApi.builder().apiKey(dashScopeApiKey).build();

        final String KNOWLEDGE_INDEX = "你的知识库";
        // 配置 DashScope 文档检索器
        DocumentRetriever documentRetriever = new DashScopeDocumentRetriever(dashScopeApi,
                // 配置 DashScope 文档检索器选项
                DashScopeDocumentRetrieverOptions.builder()
                        .withIndexName(KNOWLEDGE_INDEX)
                        .build());
        // 配置 RAG Advisor
        return RetrievalAugmentationAdvisor.builder()
                // 配置 RAG Advisor 选项
                .documentRetriever(documentRetriever)
                .build();
    }
}
