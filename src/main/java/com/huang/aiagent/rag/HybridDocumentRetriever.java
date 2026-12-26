package com.huang.aiagent.rag;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 混合检索器（降级方案）
 * 1. 优先查 PGVector 向量库；
 * 2. 向量库未命中（结果为空或低于相似度阈值）时，降级查询 MySQL candidate_info 表；
 * 3. 两者都未命中时返回空列表，由上层 Advisor 回退给大模型自身回答。
 */
@Component
@Slf4j
public class HybridDocumentRetriever implements DocumentRetriever {

    private static final int TOP_K = 5;

    private final VectorStore vectorStore;
    private final MysqlCandidateRepository mysqlCandidateRepository;

    public HybridDocumentRetriever(VectorStore vectorStore,
                                   MysqlCandidateRepository mysqlCandidateRepository) {
        this.vectorStore = vectorStore;
        this.mysqlCandidateRepository = mysqlCandidateRepository;
    }

    @Override
    public List<Document> retrieve(Query query) {
        String question = query.text();

        // 第一级：PGVector 向量检索
        try {
            List<Document> vectorDocuments = vectorStore.similaritySearch(SearchRequest.builder()
                    .query(question)
                    .topK(TOP_K)
                    .similarityThreshold(LoveAppRagCitationAdvisorConfig.RAG_SIMILARITY_THRESHOLD)
                    .build());
            if (vectorDocuments != null && !vectorDocuments.isEmpty()) {
                log.info("混合检索：PGVector 命中 {} 条资料", vectorDocuments.size());
                return vectorDocuments;
            }
            log.info("混合检索：PGVector 未命中（相似度低于 {}），降级查询 MySQL candidate_info",
                    LoveAppRagCitationAdvisorConfig.RAG_SIMILARITY_THRESHOLD);
        } catch (Exception e) {
            log.warn("混合检索：PGVector 检索异常，降级查询 MySQL candidate_info: {}", e.getMessage());
        }

        // 第二级：MySQL 关键词降级检索
        List<Document> mysqlDocuments = mysqlCandidateRepository.searchByKeyword(question, TOP_K);
        if (!mysqlDocuments.isEmpty()) {
            log.info("混合检索：MySQL candidate_info 命中 {} 条候选资料", mysqlDocuments.size());
            return mysqlDocuments;
        }

        log.info("混合检索：PGVector 与 MySQL 均未命中，回退给大模型自身回答");
        return List.of();
    }
}
