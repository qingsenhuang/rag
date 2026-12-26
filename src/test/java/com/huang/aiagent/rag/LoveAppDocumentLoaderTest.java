package com.huang.aiagent.rag;

import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.support.ResourcePatternResolver;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
@SpringBootTest
class LoveAppDocumentLoaderTest {

    @Resource
    private ResourcePatternResolver resourcePatternResolver;

    // 测试加载 Markdown 文档
    @Test
    void testLoadDocuments() throws IOException {
        LoveAppDocumentLoader loader = new LoveAppDocumentLoader(resourcePatternResolver);
        List<Document> documents = loader.loadMarkdowns();
        assertNotNull(documents);
        assertTrue(!documents.isEmpty());
    }

}