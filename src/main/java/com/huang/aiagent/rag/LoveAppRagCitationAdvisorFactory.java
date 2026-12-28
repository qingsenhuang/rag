package com.huang.aiagent.rag;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
// 原 VectorStore 版写法（已注释保留）：
// import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
// import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;
import java.util.function.Function;

/**
 * 带引用标注的 RAG Advisor 工厂
 * 在检索结果前拼接 [编号] 与来源信息，并提示模型在回答中用 [编号] 标注引用
 */
@Slf4j
public class LoveAppRagCitationAdvisorFactory {

    /**
     * 引用标注的提示模板：{query} 为用户问题，{context} 为带编号的参考资料
     */
    private static final String CITATION_PROMPT_TEMPLATE = """
            用户问题：
            {query}

            以下是从知识库检索到的参考资料，每条资料都以 [编号] 开头并注明了来源：
            ---------------------
            {context}
            ---------------------

            回答要求：
            1. 必须先逐条阅读全部参考资料：只要参考资料中包含与问题相关的信息，就必须优先且严格依据参考资料作答，
               禁止抛开参考资料用自身知识自由发挥，也不要编造资料之外的信息。
            2. 只有当参考资料为空，或全部资料都与问题无关、不足以回答问题时，才忽略这些资料，直接根据你自己的知识正常回答，
               并在回答开头说明“知识库未命中，以下为大模型自身回答”；这种情况下不需要标注编号。
            3. 凡引用某条资料的内容，必须在句末标注对应编号，如 [1]；多条资料支持同一结论时写成 [1][3]。
            4. 不要自行修改或省略资料编号，也不要编造不存在的编号。
            5. 回答应尽量覆盖参考资料中与问题相关的关键信息，不要脱离资料只给泛泛而谈的建议。

            回答：
            """;

    // 原 VectorStore 版写法（已注释保留，现改为接收 HybridDocumentRetriever）
//    public static Advisor createCitationAdvisor(VectorStore vectorStore) {
//        // 文档检索器：取最相似的 5 条资料，低于相似度阈值的视为未命中知识库
//        DocumentRetriever documentRetriever = VectorStoreDocumentRetriever.builder()
//                .vectorStore(vectorStore)
//                .topK(5)
//                .similarityThreshold(LoveAppRagCitationAdvisorConfig.RAG_SIMILARITY_THRESHOLD)
//                .build();
//
//        // 上下文增强器：给每条资料编号并附上来源，同时用带引用要求的模板组装提示词
//        ContextualQueryAugmenter queryAugmenter = ContextualQueryAugmenter.builder()
//                .documentFormatter(citationDocumentFormatter())
//                .promptTemplate(new PromptTemplate(CITATION_PROMPT_TEMPLATE))
//                .allowEmptyContext(true)
//                .build();
//
//        return RetrievalAugmentationAdvisor.builder()
//                .documentRetriever(documentRetriever)
//                .queryAugmenter(queryAugmenter)
//                .build();
//    }

    public static Advisor createCitationAdvisor(DocumentRetriever documentRetriever) {
        // 文档检索器由外部传入（HybridDocumentRetriever：PGVector 优先，未命中降级 MySQL）

        // 上下文增强器：给每条资料编号并附上来源，同时用带引用要求的模板组装提示词
        ContextualQueryAugmenter queryAugmenter = ContextualQueryAugmenter.builder()
                .documentFormatter(citationDocumentFormatter())
                .promptTemplate(new PromptTemplate(CITATION_PROMPT_TEMPLATE))
                .allowEmptyContext(true)
                .build();

        return RetrievalAugmentationAdvisor.builder()
                .documentRetriever(documentRetriever)
                .queryAugmenter(queryAugmenter)
                .build();
    }

    /**
     * 把检索到的文档格式化为带编号和来源的文本，例如：
     * [1] 来源：恋爱对象文档.md - 候选人 1｜小A
     */
    private static Function<List<Document>, String> citationDocumentFormatter() {
        return documents -> {
            if (documents == null || documents.isEmpty()) {
                return "";
            }
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < documents.size(); i++) {
                int index = i + 1;
                Document document = documents.get(i);
                String source = resolveSource(document);
                builder.append("[").append(index).append("] 来源：").append(source).append("\n")
                        .append(document.getText()).append("\n\n");
                // 打印编号对应的来源，方便对照回答中的 [编号]
                log.info("RAG 引用标注 [{}] -> {}", index, source);
            }
            return builder.toString();
        };
    }

    /**
     * 解析资料来源：文件名 + 文档第一行标题
     */
    private static String resolveSource(Document document) {
        Object filename = document.getMetadata().get("filename");
        String file = filename == null ? "未知来源" : filename.toString();
        String text = document.getText();
        String firstLine = text == null ? "" : text.strip().lines().findFirst().orElse("")
                .replaceAll("^#+\\s*", "").strip();
        if (firstLine.length() > 30) {
            firstLine = firstLine.substring(0, 30) + "...";
        }
        return firstLine.isEmpty() ? file : file + " - " + firstLine;
    }
}
