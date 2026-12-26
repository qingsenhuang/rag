package com.huang.aiagent.controller;

import com.huang.aiagent.common.Result;
import com.huang.aiagent.rag.HybridDocumentRetriever;
import com.huang.aiagent.rag.LoveAppRagCitationAdvisorConfig;
import com.huang.aiagent.rag.MysqlCandidateRepository;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 混合检索调试接口
 * 用于验证一次问题检索时：PGVector 是否命中、MySQL 是否命中、最终走了哪个数据源
 */
@RestController
@RequestMapping("/love/rag/debug")
public class RagDebugController {

    private final VectorStore vectorStore;
    private final MysqlCandidateRepository mysqlCandidateRepository;
    private final HybridDocumentRetriever hybridDocumentRetriever;

    public RagDebugController(VectorStore vectorStore,
                              MysqlCandidateRepository mysqlCandidateRepository,
                              HybridDocumentRetriever hybridDocumentRetriever) {
        this.vectorStore = vectorStore;
        this.mysqlCandidateRepository = mysqlCandidateRepository;
        this.hybridDocumentRetriever = hybridDocumentRetriever;
    }

    /**
     * 检索调试：分别输出 PGVector 命中、MySQL 命中、混合检索最终结果
     * 示例：GET /api/love/rag/debug?message=小D
     */
    @GetMapping
    public Result<Map<String, Object>> debug(@RequestParam String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("question", message);

        // 1. 单独看 PGVector 向量检索（与 HybridDocumentRetriever 相同的 topK 和相似度阈值）
        List<Document> vectorDocuments = vectorStore.similaritySearch(SearchRequest.builder()
                .query(message)
                .topK(5)
                .similarityThreshold(LoveAppRagCitationAdvisorConfig.RAG_SIMILARITY_THRESHOLD)
                .build());
        data.put("pgVectorHitCount", vectorDocuments == null ? 0 : vectorDocuments.size());
        data.put("pgVectorHits", toHitList(vectorDocuments, "pgvector"));

        // 2. 单独看 MySQL candidate_info 关键词检索
        List<Document> mysqlDocuments = mysqlCandidateRepository.searchByKeyword(message, 5);
        data.put("mysqlHitCount", mysqlDocuments.size());
        data.put("mysqlHits", toHitList(mysqlDocuments, "mysql"));

        // 3. 混合检索实际链路：PGVector 优先，未命中降级 MySQL
        List<Document> finalDocuments = hybridDocumentRetriever.retrieve(new Query(message));
        data.put("finalHitCount", finalDocuments.size());
        data.put("finalSource", resolveFinalSource(finalDocuments));
        data.put("finalHits", toHitList(finalDocuments, null));

        return Result.success(data);
    }

    private String resolveFinalSource(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return "none（PGVector 与 MySQL 均未命中，将回退大模型自身回答）";
        }
        boolean fromMysql = documents.stream()
                .anyMatch(document -> "mysql".equals(document.getMetadata().get("storage")));
        return fromMysql ? "mysql（candidate_info 关键词降级检索）" : "pgvector（向量检索）";
    }

    private List<Map<String, Object>> toHitList(List<Document> documents, String defaultStorage) {
        List<Map<String, Object>> hits = new ArrayList<>();
        if (documents == null) {
            return hits;
        }
        for (Document document : documents) {
            Map<String, Object> item = new LinkedHashMap<>();
            Object storage = document.getMetadata().getOrDefault("storage", defaultStorage);
            item.put("storage", storage);
            item.put("source", document.getMetadata().getOrDefault("filename", "未知来源"));
            Object name = document.getMetadata().get("name");
            if (name != null) {
                item.put("name", name);
            }
            Object score = document.getMetadata().get("score");
            if (score != null) {
                item.put("score", score);
            }
            String text = document.getText() == null ? "" : document.getText();
            item.put("preview", text.length() > 80 ? text.substring(0, 80) + "..." : text);
            hits.add(item);
        }
        return hits;
    }
}
