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

import java.util.List;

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
     * 表为空时加载文档并向量化入库；已有数据则跳过，避免重复写入和重复调用 Embedding 接口
     */
    @Bean
    public ApplicationRunner pgVectorStoreDocumentInitializer(VectorStore vectorStore) {
        return args -> {
            // 打印实际使用的向量库实现，确认走的是 PGVector 而不是内存向量库
            log.info("当前向量库实现: {}", vectorStore.getClass().getName());

            String qualifiedTableName = schemaName + "." + tableName;
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM " + qualifiedTableName, Integer.class);
            if (count != null && count > 0) {
                log.info("PGVector 知识库 {} 已有 {} 条数据，跳过初始化", qualifiedTableName, count);
                return;
            }
            // 加载 Markdown 文档
            List<Document> documents = loveAppDocumentLoader.loadMarkdowns();
            // 分批写入：一次提交超过接口上限会被拒绝
            for (int i = 0; i < documents.size(); i += EMBEDDING_BATCH_SIZE) {
                List<Document> batch = documents.subList(i,
                        Math.min(i + EMBEDDING_BATCH_SIZE, documents.size()));
                vectorStore.add(batch);
                log.info("已写入批次 [{}-{}]，共 {} 条", i + 1, i + batch.size(), documents.size());
            }

            log.info("PGVector 知识库初始化完成，写入 {} 条文档", documents.size());
        };
    }
}
