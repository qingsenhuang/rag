package com.huang.aiagent.rag;

import com.huang.aiagent.mysql.MysqlQaRepository;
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
 * 1. 优先查 PGVector 向量库（通用问答 + 候选人文档）；
 * 2. 向量库未命中（结果为空或低于相似度阈值）时，降级查询 MySQL love_qa 通用问答表；
 * 3. 两者都未命中时返回空列表，由上层 Advisor 回退给大模型自身回答。
 */
@Component
@Slf4j
public class HybridDocumentRetriever implements DocumentRetriever {

    private static final int TOP_K = 5;

    private final VectorStore vectorStore;
    private final MysqlQaRepository mysqlQaRepository;

    public HybridDocumentRetriever(VectorStore vectorStore,
                                   MysqlQaRepository mysqlQaRepository) {
        this.vectorStore = vectorStore;
        this.mysqlQaRepository = mysqlQaRepository;
    }

    @Override
    public List<Document> retrieve(Query query) {
        String question = query.text();
        long totalStart = System.currentTimeMillis();

        // 第一级：PGVector 向量检索
        long pgStart = System.currentTimeMillis();
        try {
            List<Document> vectorDocuments = vectorStore.similaritySearch(SearchRequest.builder()
                    .query(question)
                    .topK(TOP_K)
                    .similarityThreshold(LoveAppRagCitationAdvisorConfig.RAG_SIMILARITY_THRESHOLD)
                    .build());
            long pgElapsed = System.currentTimeMillis() - pgStart;
            if (vectorDocuments != null && !vectorDocuments.isEmpty()) {
                log.info("[混合检索] 问题=\"{}\" | PG命中={} 耗时={}ms 来源文件={} | 最终来源=pgvector | 总耗时={}ms",
                        question, vectorDocuments.size(), pgElapsed, filenames(vectorDocuments),
                        System.currentTimeMillis() - totalStart);
                return vectorDocuments;
            }
            log.info("[混合检索] 问题=\"{}\" | PG命中=0（相似度低于 {}）耗时={}ms，降级查询 MySQL love_qa",
                    question, LoveAppRagCitationAdvisorConfig.RAG_SIMILARITY_THRESHOLD, pgElapsed);
        } catch (Exception e) {
            log.warn("[混合检索] 问题=\"{}\" | PG检索异常，降级查询 MySQL love_qa: {}",
                    question, e.getMessage());
        }

        // 第二级：MySQL 通用问答表关键词/全文降级检索
        long mysqlStart = System.currentTimeMillis();
        List<Document> mysqlDocuments = mysqlQaRepository.searchByKeyword(question, TOP_K);
        long mysqlElapsed = System.currentTimeMillis() - mysqlStart;
        if (!mysqlDocuments.isEmpty()) {
            log.info("[混合检索] 问题=\"{}\" | PG命中=0 | MySQL-QA命中={} 耗时={}ms 来源文件={} | 最终来源=mysql-qa | 总耗时={}ms",
                    question, mysqlDocuments.size(), mysqlElapsed, filenames(mysqlDocuments),
                    System.currentTimeMillis() - totalStart);
            return mysqlDocuments;
        }

        log.info("[混合检索] 问题=\"{}\" | PG命中=0 | MySQL-QA命中=0 耗时={}ms | 最终来源=none（回退大模型自身回答） | 总耗时={}ms",
                question, mysqlElapsed, System.currentTimeMillis() - totalStart);
        return List.of();
    }

    private String filenames(List<Document> documents) {
        return documents.stream()
                .map(document -> String.valueOf(document.getMetadata().getOrDefault("filename", "未知来源")))
                .distinct()
                .toList()
                .toString();
    }
}
