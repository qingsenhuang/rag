package com.huang.aiagent.rag;

import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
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
     * 知识库召回相似度阈值：低于该值的资料视为未命中，避免把无关资料塞给模型
     */
    public static final double RAG_SIMILARITY_THRESHOLD = 0.5;

    /**
     * 知识库问答提示模板：命中知识库时依据资料回答，未命中时回退到大模型自身知识回答
     * 占位符：{query} 用户问题，{question_answer_context} 检索到的资料
     */
    private static final String FALLBACK_PROMPT_TEMPLATE = """
            用户问题：
            {query}

            以下是从知识库检索到的参考资料（可能为空或与问题无关）：
            ---------------------
            {question_answer_context}
            ---------------------

            回答要求：
            1. 必须先逐条阅读全部参考资料：只要参考资料中包含与问题相关的信息，就必须优先且严格依据参考资料回答，
               禁止抛开参考资料用自身知识自由发挥，也不要编造资料之外的信息。
            2. 只有当参考资料为空，或全部资料都与问题无关、不足以回答问题时，才忽略这些资料，直接根据你自己的知识正常回答，
               并在回答开头说明“知识库未命中，以下为大模型自身回答”。
            3. 不要仅因为参考资料里没有答案就拒绝回答。
            4. 回答应尽量覆盖参考资料中与问题相关的关键信息，不要脱离资料只给泛泛而谈的建议。

            回答：
            """;

    /**
     * PG 知识库问答 Advisor（原 new QuestionAnswerAdvisor(vectorStore) 的 Bean 化写法）
     */
    @Bean
    public Advisor loveAppQuestionAnswerAdvisor(VectorStore vectorStore) {
        return QuestionAnswerAdvisor.builder(vectorStore)
                .searchRequest(SearchRequest.builder()
                        .topK(5)
                        // 相似度阈值：低于阈值的文档不会被召回，视为知识库未命中
                        .similarityThreshold(RAG_SIMILARITY_THRESHOLD)
                        .build())
                // 自定义提示模板：未命中知识库时回退到大模型自身回答，而不是直接拒答
                .promptTemplate(new PromptTemplate(FALLBACK_PROMPT_TEMPLATE))
                .build();
    }

    /**
     * 混合检索版知识库问答提示模板（不要求引用编号）
     * 占位符：{query} 用户问题，{context} 检索到的资料（来自 PGVector 或 MySQL 降级结果）
     */
    private static final String HYBRID_RAG_PROMPT_TEMPLATE = """
            用户问题：
            {query}

            以下是从知识库检索到的参考资料（可能为空或与问题无关）：
            ---------------------
            {context}
            ---------------------

            回答要求：
            1. 必须先逐条阅读全部参考资料：只要参考资料中包含与问题相关的信息，就必须优先且严格依据参考资料回答，
               禁止抛开参考资料用自身知识自由发挥，也不要编造资料之外的信息。
            2. 只有当参考资料为空，或全部资料都与问题无关、不足以回答问题时，才忽略这些资料，直接根据你自己的知识正常回答，
               并在回答开头说明“知识库未命中，以下为大模型自身回答”。
            3. 不要仅因为参考资料里没有答案就拒绝回答。
            4. 回答应尽量覆盖参考资料中与问题相关的关键信息，不要脱离资料只给泛泛而谈的建议。

            回答：
            """;

    /**
     * 混合检索版知识库问答 Advisor：PGVector 向量检索未命中时降级查询 MySQL candidate_info
     */
    @Bean
    public Advisor loveAppHybridRagAdvisor(HybridDocumentRetriever hybridDocumentRetriever) {
        return RetrievalAugmentationAdvisor.builder()
                .documentRetriever(hybridDocumentRetriever)
                .queryAugmenter(ContextualQueryAugmenter.builder()
                        .promptTemplate(new PromptTemplate(HYBRID_RAG_PROMPT_TEMPLATE))
                        .allowEmptyContext(true)
                        .build())
                .build();
    }

    /**
     * 暴露带引用标注的 RAG Advisor Bean，供 LoveApp 通过 @Resource 按名称注入
     */
    // 原纯 PGVector 版写法（已注释保留）：
//    @Bean
//    public Advisor loveAppRagCitationAdvisor(VectorStore vectorStore) {
//        return LoveAppRagCitationAdvisorFactory.createCitationAdvisor(vectorStore);
//    }
    @Bean
    public Advisor loveAppRagCitationAdvisor(HybridDocumentRetriever hybridDocumentRetriever) {
        return LoveAppRagCitationAdvisorFactory.createCitationAdvisor(hybridDocumentRetriever);
    }
}
