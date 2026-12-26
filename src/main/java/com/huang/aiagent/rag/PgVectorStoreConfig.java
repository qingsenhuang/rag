package com.huang.aiagent.rag;

import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * @Author huang
 **/

/**
 * PGVector 向量存储配置类
 * PgVectorStore 本身由 spring-ai-pgvector-store-spring-boot-starter 自动配置（读取 spring.ai.vectorstore.pgvector.*）
 * 这里负责把 Markdown 知识库写入 PGVector，替代原先内存向量库的初始化逻辑
 */
@Configuration
@Slf4j
public class PgVectorStoreConfig {

    // DashScope 嵌入接口单次批量限制：text-embedding-v1/v2 最多 25 条，text-embedding-v3 最多 10 条
    // 这里取 10，兼容所有模型，避免超限报错
    private static final int EMBEDDING_BATCH_SIZE = 10;

    /**
     * 候选人档案文档，入库时打上 doc_type=candidate 标签，其余文档为通用问答 doc_type=qa
     */
    private static final String CANDIDATE_FILE = "恋爱对象文档.md";

   @Resource
    private LoveAppDocumentLoader loveAppDocumentLoader;

    @Resource
    private JdbcTemplate jdbcTemplate;

    @Value("${spring.ai.vectorstore.pgvector.schema-name:public}")
    private String schemaName;

    @Value("${spring.ai.vectorstore.pgvector.table-name:vector_store}")
    private String tableName;

    /**
     * 启动后初始化知识库：
     * 按切片内容 hash 做增量幂等写入，已存在则跳过，避免重复写入和重复调用 Embedding 接口
     */
    @Bean
    public ApplicationRunner pgVectorStoreDocumentInitializer(VectorStore vectorStore) {
        return args -> {
            // 打印实际使用的向量库实现，确认走的是 PGVector 而不是内存向量库
            log.info("当前向量库实现: {}", vectorStore.getClass().getName());

            // 知识库入库放到后台线程，文档较多时避免阻塞应用启动
            CompletableFuture.runAsync(() -> {
                try {
                    syncKnowledgeBase(vectorStore);
                } catch (Exception e) {
                    log.error("[PGVector] 后台知识库入库失败: {}", e.getMessage(), e);
                }
            });
        };
    }

    /**
     * 知识库文档入库（增量幂等）
     * 1. 为 metadata 建 GIN 索引、为 doc_hash 建唯一索引；
     * 2. 已有 doc_hash 的切片跳过，只写入新增/变更的切片；
     * 3. metadata 中写入 doc_type（qa/candidate）与 doc_hash，便于检索过滤和增量同步；
     * 4. 文件内容变更或旧版无 doc_hash 的失效切片，在新切片写入后清理。
     */
    public synchronized PgSyncResult syncKnowledgeBase(VectorStore vectorStore) {
        long start = System.currentTimeMillis();
        String qualifiedTableName = schemaName + "." + tableName;
        ensureIndexes(qualifiedTableName);

        Set<String> existingHashes = new HashSet<>(jdbcTemplate.queryForList(
                "SELECT metadata->>'doc_hash' FROM " + qualifiedTableName + " WHERE metadata ? 'doc_hash'",
                String.class));

        // 加载 Markdown 文档
        List<Document> documents = loveAppDocumentLoader.loadMarkdowns();
        List<Document> toAdd = new ArrayList<>();
        Map<String, Set<String>> currentHashesByFile = new HashMap<>();
        int skipped = 0;
        for (Document document : documents) {
            String filename = String.valueOf(document.getMetadata().getOrDefault("filename", ""));
            String text = document.getText() == null ? "" : document.getText();
            String docType = CANDIDATE_FILE.equals(filename) ? "candidate" : "qa";
            String docHash = sha256(filename + "\n" + text);
            currentHashesByFile.computeIfAbsent(filename, key -> new HashSet<>()).add(docHash);
            if (existingHashes.contains(docHash)) {
                skipped++;
                continue;
            }
            Map<String, Object> metadata = new HashMap<>(document.getMetadata());
            metadata.put("doc_type", docType);
            metadata.put("doc_hash", docHash);
            toAdd.add(new Document(text, metadata));
            existingHashes.add(docHash);
            if (document.getId() != null) {
                log.debug("[PGVector] 切片 {} 准备入库，doc_type={}，doc_hash={}",
                        document.getId(), docType, docHash.substring(0, 8));
            }
        }

        // 收集失效切片（当前文件的新 hash 集合里不存在，或旧版数据没有 doc_hash）
        List<String> staleIds = new ArrayList<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT id::text AS id, metadata->>'filename' AS filename, metadata->>'doc_hash' AS doc_hash FROM "
                            + qualifiedTableName);
            for (Map<String, Object> row : rows) {
                String filename = row.get("filename") == null ? "" : row.get("filename").toString();
                Set<String> currentHashes = currentHashesByFile.get(filename);
                if (currentHashes == null) {
                    continue;
                }
                String docHash = row.get("doc_hash") == null ? "" : row.get("doc_hash").toString();
                if (!currentHashes.contains(docHash)) {
                    staleIds.add(row.get("id").toString());
                }
            }
        } catch (Exception e) {
            log.warn("[PGVector] 查询失效切片失败，跳过清理: {}", e.getMessage());
        }

        if (toAdd.isEmpty()) {
            log.info("[PGVector] 知识库无新增切片，跳过写入（扫描 {} 条，已存在 {} 条）", documents.size(), skipped);
        } else {
            // 分批写入：一次提交超过接口上限会被拒绝
            for (int i = 0; i < toAdd.size(); i += EMBEDDING_BATCH_SIZE) {
                List<Document> batch = toAdd.subList(i,
                        Math.min(i + EMBEDDING_BATCH_SIZE, toAdd.size()));
                long batchStart = System.currentTimeMillis();
                vectorStore.add(batch);
                log.info("[PGVector] 已写入批次 [{}-{}]，共 {} 条待写入，耗时 {} ms",
                        i + 1, i + batch.size(), toAdd.size(), System.currentTimeMillis() - batchStart);
            }
        }

        int removed = 0;
        if (!staleIds.isEmpty()) {
            try {
                vectorStore.delete(staleIds);
                removed = staleIds.size();
                log.info("[PGVector] 已清理失效切片 {} 条（内容变更或旧版无 doc_hash）", removed);
            } catch (Exception e) {
                log.warn("[PGVector] 清理失效切片失败: {}", e.getMessage());
            }
        }

        Integer total = jdbcTemplate.queryForObject("SELECT count(*) FROM " + qualifiedTableName, Integer.class);
        Map<String, Integer> byType = queryCountByDocType(qualifiedTableName);
        long elapsed = System.currentTimeMillis() - start;
        log.info("[PGVector] 知识库入库完成：扫描 {} 条，新增 {} 条，清理 {} 条，跳过 {} 条，当前总数 {} 条（按类型 {}），耗时 {} ms",
                documents.size(), toAdd.size(), removed, skipped, total == null ? 0 : total, byType, elapsed);
        return new PgSyncResult(documents.size(), toAdd.size(), removed, skipped,
                total == null ? 0 : total, elapsed);
    }

    /**
     * 向量库统计信息，供调试接口使用
     */
    public Map<String, Object> stats() {
        String qualifiedTableName = schemaName + "." + tableName;
        Map<String, Object> data = new HashMap<>();
        try {
            Integer total = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM " + qualifiedTableName, Integer.class);
            data.put("pgVectorTotal", total == null ? 0 : total);
            data.put("pgVectorByType", queryCountByDocType(qualifiedTableName));
        } catch (Exception e) {
            log.warn("[PGVector] 查询向量库统计失败: {}", e.getMessage());
            data.put("pgVectorTotal", 0);
            data.put("pgVectorByType", Map.of());
        }
        return data;
    }

    private void ensureIndexes(String qualifiedTableName) {
        try {
            jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_vector_store_metadata_gin ON "
                    + qualifiedTableName + " USING GIN (metadata)");
        } catch (Exception e) {
            log.warn("[PGVector] 创建 metadata GIN 索引失败: {}", e.getMessage());
        }
        try {
            jdbcTemplate.execute("CREATE UNIQUE INDEX IF NOT EXISTS uk_vector_store_doc_hash ON "
                    + qualifiedTableName + " ((metadata->>'doc_hash'))");
        } catch (Exception e) {
            log.warn("[PGVector] 创建 doc_hash 唯一索引失败: {}", e.getMessage());
        }
    }

    private Map<String, Integer> queryCountByDocType(String qualifiedTableName) {
        Map<String, Integer> result = new HashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT COALESCE(metadata->>'doc_type', 'unknown') AS doc_type, count(*) AS cnt FROM "
                            + qualifiedTableName + " GROUP BY 1");
            for (Map<String, Object> row : rows) {
                Object type = row.get("doc_type");
                Object cnt = row.get("cnt");
                result.put(type == null ? "unknown" : type.toString(),
                        cnt == null ? 0 : ((Number) cnt).intValue());
            }
        } catch (Exception e) {
            log.warn("[PGVector] 统计 doc_type 数量失败: {}", e.getMessage());
        }
        return result;
    }

    private String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("计算 SHA-256 失败", e);
        }
    }

    /**
     * PGVector 入库同步结果：扫描/新增/清理/跳过/当前总数/耗时
     */
    public record PgSyncResult(int scanned, int added, int removed, int skipped, int total, long elapsedMs) {
    }
}
