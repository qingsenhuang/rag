package com.huang.aiagent.rag;

import jakarta.annotation.Resource;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

/**
 * PgVectorStoreConfig 测试类
 * 验证点：
 * 1. 向量库 Bean 是 PgVectorStore（自动配置生效，而非内存向量库）
 * 2. vector_store 表已自动创建，embedding 维度与配置一致
 * 3. 知识库文档已入库
 * 4. 写入 / 语义检索 / 删除 闭环正常
 * 注意：需要 PostgreSQL 可连通、DashScope API Key 有效（写入时要调用 Embedding 接口）
 */
@SpringBootTest
class PgVectorStoreConfigTest {

    private static final String TEST_CONTENT = "测试候选人小Z：喜欢爬山、徒步和科幻电影，性格沉稳内敛，作息规律";
    private static final String TEST_QUERY = "想找一个喜欢爬山的候选人";

    @Resource
    private VectorStore vectorStore;

    @Resource
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("向量库 Bean 应为 PgVectorStore，说明走的是 PGVector 自动配置")
    void shouldInjectPgVectorStore() {
        Assertions.assertInstanceOf(PgVectorStore.class, vectorStore);
    }

    @Test
    @DisplayName("vector_store 表已创建，且 embedding 列维度为 1536")
    void shouldCreateVectorStoreTableWithExpectedDimension() {
        String columnType = jdbcTemplate.queryForObject(
                "SELECT format_type(atttypid, atttypmod) FROM pg_attribute "
                        + "WHERE attrelid = 'public.vector_store'::regclass AND attname = 'embedding'",
                String.class);
        Assertions.assertNotNull(columnType);
        Assertions.assertTrue(columnType.contains("1536"),
                "embedding 维度应为 1536（text-embedding-v1/v2），实际为: " + columnType);
    }

    @Test
    @DisplayName("知识库文档已写入 vector_store 表")
    void shouldInitializeKnowledgeBase() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.vector_store", Integer.class);
        Assertions.assertNotNull(count);
        Assertions.assertTrue(count > 0, "vector_store 表为空，请检查知识库初始化是否执行");
    }

    @Test
    @DisplayName("写入文档后可按语义检索到，测试结束自动清理")
    void shouldAddSearchAndDeleteDocument() {
        Document document = new Document(TEST_CONTENT, Map.of("source", "PgVectorStoreConfigTest"));
        vectorStore.add(List.of(document));
        try {
            List<Document> results = vectorStore.similaritySearch(
                    SearchRequest.builder().query(TEST_QUERY).topK(3).build());
            Assertions.assertNotNull(results);
            Assertions.assertFalse(results.isEmpty(), "检索结果不应为空");
            Assertions.assertTrue(
                    results.stream().anyMatch(doc -> document.getId().equals(doc.getId())),
                    "检索结果中应包含刚写入的测试文档");
        } finally {
            // 清理测试数据，避免污染知识库
            vectorStore.delete(List.of(document.getId()));
        }
    }
}
