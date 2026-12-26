package com.huang.aiagent.controller;

import com.huang.aiagent.common.Result;
import com.huang.aiagent.mysql.MysqlCandidateRepository;
import com.huang.aiagent.mysql.MysqlJdbcProvider;
import com.huang.aiagent.mysql.MysqlQaRepository;
import com.huang.aiagent.rag.HybridDocumentRetriever;
import com.huang.aiagent.rag.LoveAppRagCitationAdvisorConfig;
import com.huang.aiagent.rag.PgVectorStoreConfig;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 数据源调试接口
 * 用于验证一次问题检索时：PGVector 是否命中、MySQL love_qa 降级是否命中、MySQL candidate_info 推荐查询是否正常
 */
@RestController
@RequestMapping("/love/rag/debug")
public class RagDebugController {

    private final VectorStore vectorStore;
    private final MysqlQaRepository mysqlQaRepository;
    private final MysqlCandidateRepository mysqlCandidateRepository;
    private final HybridDocumentRetriever hybridDocumentRetriever;
    private final PgVectorStoreConfig pgVectorStoreConfig;
    private final MysqlJdbcProvider mysqlJdbcProvider;

    public RagDebugController(VectorStore vectorStore,
                              MysqlQaRepository mysqlQaRepository,
                              MysqlCandidateRepository mysqlCandidateRepository,
                              HybridDocumentRetriever hybridDocumentRetriever,
                              PgVectorStoreConfig pgVectorStoreConfig,
                              MysqlJdbcProvider mysqlJdbcProvider) {
        this.vectorStore = vectorStore;
        this.mysqlQaRepository = mysqlQaRepository;
        this.mysqlCandidateRepository = mysqlCandidateRepository;
        this.hybridDocumentRetriever = hybridDocumentRetriever;
        this.pgVectorStoreConfig = pgVectorStoreConfig;
        this.mysqlJdbcProvider = mysqlJdbcProvider;
    }

    /**
     * 完整混合检索链路调试：PGVector → MySQL love_qa 降级 → 回退大模型
     * 示例：GET /api/love/rag/debug?message=第一次相亲要注意什么
     */
    @GetMapping
    public Result<Map<String, Object>> debug(@RequestParam String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("question", message);
        List<Map<String, Object>> steps = new ArrayList<>();

        // 1. 单独看 PGVector 向量检索（与 HybridDocumentRetriever 相同的 topK 和相似度阈值）
        long pgStart = System.currentTimeMillis();
        List<Document> vectorDocuments = vectorStore.similaritySearch(SearchRequest.builder()
                .query(message)
                .topK(5)
                .similarityThreshold(LoveAppRagCitationAdvisorConfig.RAG_SIMILARITY_THRESHOLD)
                .build());
        long pgElapsed = System.currentTimeMillis() - pgStart;
        data.put("pgVectorHitCount", vectorDocuments == null ? 0 : vectorDocuments.size());
        data.put("pgVectorHits", toHitList(vectorDocuments, "pgvector"));
        data.put("pgVectorElapsedMs", pgElapsed);
        steps.add(step("pgvector", vectorDocuments == null ? 0 : vectorDocuments.size(), pgElapsed));

        // 2. 单独看 MySQL love_qa 通用问答检索（降级数据源）
        long qaStart = System.currentTimeMillis();
        List<Document> qaDocuments = mysqlQaRepository.searchByKeyword(message, 5);
        long qaElapsed = System.currentTimeMillis() - qaStart;
        data.put("mysqlQaHitCount", qaDocuments.size());
        data.put("mysqlQaHits", toHitList(qaDocuments, "mysql-qa"));
        data.put("mysqlQaElapsedMs", qaElapsed);
        steps.add(step("mysql-qa", qaDocuments.size(), qaElapsed));

        // 3. 混合检索实际链路：PGVector 优先，未命中降级 MySQL love_qa
        long finalStart = System.currentTimeMillis();
        List<Document> finalDocuments = hybridDocumentRetriever.retrieve(new Query(message));
        long finalElapsed = System.currentTimeMillis() - finalStart;
        data.put("finalHitCount", finalDocuments.size());
        data.put("finalSource", resolveFinalSource(finalDocuments));
        data.put("finalHits", toHitList(finalDocuments, null));
        data.put("finalElapsedMs", finalElapsed);
        data.put("steps", steps);
        return Result.success(data);
    }

    /**
     * 只测 PGVector 向量检索
     */
    @GetMapping("/pgvector")
    public Result<Map<String, Object>> debugPgVector(@RequestParam String message) {
        long start = System.currentTimeMillis();
        List<Document> documents = vectorStore.similaritySearch(SearchRequest.builder()
                .query(message)
                .topK(5)
                .similarityThreshold(LoveAppRagCitationAdvisorConfig.RAG_SIMILARITY_THRESHOLD)
                .build());
        long elapsed = System.currentTimeMillis() - start;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("question", message);
        data.put("hitCount", documents == null ? 0 : documents.size());
        data.put("hits", toHitList(documents, "pgvector"));
        data.put("elapsedMs", elapsed);
        return Result.success(data);
    }

    /**
     * 只测 MySQL love_qa 通用问答检索（含是否走全文索引）
     */
    @GetMapping("/mysql-qa")
    public Result<Map<String, Object>> debugMysqlQa(@RequestParam String message) {
        long start = System.currentTimeMillis();
        List<Document> documents = mysqlQaRepository.searchByKeyword(message, 5);
        long elapsed = System.currentTimeMillis() - start;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("question", message);
        data.put("hitCount", documents.size());
        data.put("hits", toHitList(documents, "mysql-qa"));
        data.put("elapsedMs", elapsed);
        data.put("fullTextEnabled", mysqlQaRepository.isFullTextEnabled());
        return Result.success(data);
    }

    /**
     * 只测 MySQL candidate_info 候选人检索（推荐链路数据源）
     */
    @GetMapping("/candidates")
    public Result<Map<String, Object>> debugCandidates(@RequestParam String message) {
        long start = System.currentTimeMillis();
        List<Document> keywordDocuments = mysqlCandidateRepository.searchByKeyword(message, 5);
        List<Document> listDocuments = mysqlCandidateRepository.listCandidates(10);
        long elapsed = System.currentTimeMillis() - start;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("question", message);
        data.put("keywordHitCount", keywordDocuments.size());
        data.put("keywordHits", toHitList(keywordDocuments, "mysql-candidate"));
        data.put("listCount", listDocuments.size());
        data.put("listNames", listDocuments.stream()
                .map(document -> String.valueOf(document.getMetadata().getOrDefault("name", "")))
                .toList());
        data.put("elapsedMs", elapsed);
        return Result.success(data);
    }

    /**
     * 各数据源状态统计
     */
    @GetMapping("/stats")
    public Result<Map<String, Object>> stats() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.putAll(pgVectorStoreConfig.stats());
        data.put("loveQaCount", mysqlQaRepository.count());
        data.put("mysqlQaReady", mysqlQaRepository.isReady());
        data.put("mysqlQaFullTextEnabled", mysqlQaRepository.isFullTextEnabled());
        data.put("candidateCount", mysqlCandidateRepository.size());
        data.put("mysqlCandidateReady", mysqlCandidateRepository.isReady());
        data.put("mysqlConnected", mysqlJdbcProvider.ping());
        return Result.success(data);
    }

    /**
     * 手动触发 MySQL love_qa 从 Markdown 同步（幂等，可重复调用）
     */
    @PostMapping("/mysql-qa/resync")
    public Result<MysqlQaRepository.SyncResult> resyncMysqlQa() {
        return Result.success(mysqlQaRepository.syncFromMarkdown());
    }

    /**
     * 手动触发 PGVector 从 Markdown 增量入库
     */
    @PostMapping("/pgvector/resync")
    public Result<PgVectorStoreConfig.PgSyncResult> resyncPgVector() {
        return Result.success(pgVectorStoreConfig.syncKnowledgeBase(vectorStore));
    }

    private Map<String, Object> step(String source, int hitCount, long elapsedMs) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("source", source);
        step.put("hitCount", hitCount);
        step.put("elapsedMs", elapsedMs);
        return step;
    }

    private String resolveFinalSource(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return "none（PGVector 与 MySQL love_qa 均未命中，将回退大模型自身回答）";
        }
        boolean fromMysqlQa = documents.stream()
                .anyMatch(document -> "mysql-qa".equals(document.getMetadata().get("storage")));
        return fromMysqlQa ? "mysql-qa（love_qa 关键词/全文降级检索）" : "pgvector（向量检索）";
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
            Object docType = document.getMetadata().get("doc_type");
            if (docType != null) {
                item.put("docType", docType);
            }
            Object docHash = document.getMetadata().get("doc_hash");
            if (docHash != null && docHash.toString().length() >= 8) {
                item.put("docHash", docHash.toString().substring(0, 8));
            }
            Object name = document.getMetadata().get("name");
            if (name != null) {
                item.put("name", name);
            }
            Object category = document.getMetadata().get("category");
            if (category != null) {
                item.put("category", category);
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
