package com.huang.aiagent.mysql;

import com.huang.aiagent.rag.LoveAppDocumentLoader;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/**
 * MySQL 通用恋爱问答仓储（love_qa 表）
 * 职责：
 * 1. 启动时异步从 classpath:document/*.md（排除候选人文档）解析通用问答并批量导入 love_qa，不阻塞应用启动；
 * 2. 作为混合检索的降级数据源：PGVector 语义检索未命中时，按全文/关键词检索通用问答。
 */
@Component
@Slf4j
public class MysqlQaRepository {

    /**
     * 候选人档案文档，不导入通用问答表（候选人数据单独放 candidate_info）
     */
    private static final String CANDIDATE_FILE = "恋爱对象文档.md";

    /**
     * 关键词检索时忽略的常见二字停用词，避免"我的""喜欢"之类词误命中
     */
    private static final Set<String> STOP_TOKENS = Set.of(
            "我的", "我是", "喜欢", "希望", "对方", "一个", "什么", "怎么", "可以", "能够",
            "想要", "比较", "一起", "有点", "不要", "就是", "这样", "那样", "觉得", "如果",
            "或者", "还有", "但是", "也是", "是否", "有没", "没有", "适合", "推荐", "帮我"
    );

    private static final Pattern HEADING_NUMBER_PREFIX = Pattern.compile("^\\d+[.、．]\\s*");

    private final JdbcTemplate jdbcTemplate;
    private final LoveAppDocumentLoader documentLoader;

    private volatile boolean ready = false;

    /**
     * FULLTEXT ngram 全文索引是否可用，不可用时自动退回关键词打分
     */
    private volatile boolean fullTextEnabled = false;

    public MysqlQaRepository(MysqlJdbcProvider mysqlJdbcProvider,
                             LoveAppDocumentLoader documentLoader) {
        this.jdbcTemplate = mysqlJdbcProvider.jdbcTemplate();
        this.documentLoader = documentLoader;
    }

    @PostConstruct
    public void init() {
        // 启动同步放到后台线程，文档较多时避免阻塞应用启动；未就绪期间通用问答检索会自动降级
        CompletableFuture.runAsync(this::initialize);
    }

    private void initialize() {
        long start = System.currentTimeMillis();
        try {
            SyncResult syncResult = syncFromMarkdown();
            log.info("[MySQL-QA] love_qa 后台初始化完成：当前共 {} 条，同步新增 {} 条，耗时 {} ms",
                    count(), syncResult.inserted(), System.currentTimeMillis() - start);
        } catch (Exception e) {
            ready = false;
            log.error("[MySQL-QA] love_qa 初始化失败，通用问答降级将跳过 MySQL: {}", e.getMessage(), e);
        }
    }

    private void ensureTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS love_qa (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    question VARCHAR(500) NOT NULL COMMENT '问题/小节标题',
                    answer TEXT NOT NULL COMMENT '答案/正文',
                    category VARCHAR(50) COMMENT '分类：相亲/沟通/约会/矛盾/单身/恋爱/已婚',
                    source_file VARCHAR(200) COMMENT '来源 Markdown 文件名',
                    content_hash CHAR(64) NOT NULL COMMENT 'question+answer 的 SHA-256，幂等用',
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_love_qa_hash (content_hash)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='通用恋爱问答知识库'
                """);
    }

    /**
     * 创建 ngram 全文索引；低版本 MySQL 不支持 ngram 时仅记录告警，检索走关键词打分
     */
    private void ensureFullTextIndex() {
        Integer exists = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'love_qa'
                  AND index_name = 'ft_love_qa_qa'
                """, Integer.class);
        if (exists != null && exists > 0) {
            fullTextEnabled = true;
            return;
        }
        try {
            jdbcTemplate.execute("ALTER TABLE love_qa ADD FULLTEXT INDEX ft_love_qa_qa (question, answer) WITH PARSER ngram");
            fullTextEnabled = true;
            log.info("[MySQL-QA] love_qa 已创建 ngram 全文索引 ft_love_qa_qa");
        } catch (Exception e) {
            fullTextEnabled = false;
            log.warn("[MySQL-QA] love_qa 创建 ngram 全文索引失败，检索将使用关键词打分: {}", e.getMessage());
        }
    }

    /**
     * 从 Markdown 知识库文档同步通用问答到 love_qa（幂等、批量写入）
     * 注意：MarkdownDocumentReader 已按标题切片，标题在 metadata.title、正文在 text 中（正文不含 ## / #### 标记），
     * 所以每条 Document 即一条问答：FAQ 的 "#### 问题" 与主题文档的 "## 小节" 统一按 title + text 处理；
     * 已存在的 content_hash 跳过，内容变化后的旧记录自动删除。
     */
    public synchronized SyncResult syncFromMarkdown() {
        ensureTable();
        ensureFullTextIndex();
        long start = System.currentTimeMillis();
        int scanned = 0;
        int inserted = 0;
        int removed = 0;
        int skipped = 0;

        List<Document> documents = documentLoader.loadMarkdowns();
        // 按文件名分组，每篇文档作为一个同步单元
        Map<String, List<Document>> documentsByFile = new LinkedHashMap<>();
        for (Document document : documents) {
            String filename = String.valueOf(document.getMetadata().getOrDefault("filename", ""));
            if (filename.isBlank() || CANDIDATE_FILE.equals(filename)) {
                continue;
            }
            documentsByFile.computeIfAbsent(filename, key -> new ArrayList<>()).add(document);
        }

        for (Map.Entry<String, List<Document>> fileEntry : documentsByFile.entrySet()) {
            String filename = fileEntry.getKey();
            String category = resolveCategory(filename);
            Map<String, QaEntry> entries = new LinkedHashMap<>();
            for (Document document : fileEntry.getValue()) {
                String title = String.valueOf(document.getMetadata().getOrDefault("title", "")).strip();
                String text = document.getText() == null ? "" : document.getText().strip();
                if (title.isBlank() || text.isBlank()) {
                    continue;
                }
                String question = cleanHeading(title);
                String answer = stripAnswerPrefix(text);
                if (question.isBlank() || answer.isBlank()) {
                    continue;
                }
                String contentHash = sha256(question + "\n" + answer);
                entries.putIfAbsent(contentHash,
                        new QaEntry(question, answer, category, filename, contentHash));
            }
            if (entries.isEmpty()) {
                log.warn("[MySQL-QA] 文档 {} 未解析出问答条目，已跳过", filename);
                continue;
            }
            scanned += entries.size();

            Set<String> existingHashes = new HashSet<>(jdbcTemplate.queryForList(
                    "SELECT content_hash FROM love_qa WHERE source_file = ?", String.class, filename));

            // 删除内容已变更（新 hash 集合里不存在）的旧条目
            for (String oldHash : existingHashes) {
                if (!entries.containsKey(oldHash)) {
                    removed += jdbcTemplate.update(
                            "DELETE FROM love_qa WHERE source_file = ? AND content_hash = ?", filename, oldHash);
                }
            }

            // 批量插入新增条目
            List<QaEntry> toInsert = entries.values().stream()
                    .filter(entry -> !existingHashes.contains(entry.contentHash()))
                    .toList();
            int fileSkipped = entries.size() - toInsert.size();
            skipped += fileSkipped;
            if (!toInsert.isEmpty()) {
                List<Object[]> batchArgs = toInsert.stream()
                        .map(entry -> new Object[]{
                                entry.question(), entry.answer(), entry.category(),
                                entry.sourceFile(), entry.contentHash()
                        })
                        .toList();
                jdbcTemplate.batchUpdate("""
                        INSERT IGNORE INTO love_qa
                            (question, answer, category, source_file, content_hash)
                        VALUES (?, ?, ?, ?, ?)
                        """, batchArgs);
                inserted += toInsert.size();
            }
            log.info("[MySQL-QA] 同步文档 {}（分类：{}）：解析 {} 条，新增 {} 条，跳过 {} 条",
                    filename, category, entries.size(), toInsert.size(), fileSkipped);
        }

        // 清理已从 classpath 移除或改名的文档遗留的旧问答，保证 love_qa 与当前 Markdown 文档保持一致
        Set<String> currentFiles = documentsByFile.keySet();
        if (!currentFiles.isEmpty()) {
            List<String> existingFiles = jdbcTemplate.queryForList(
                    "SELECT DISTINCT source_file FROM love_qa WHERE source_file IS NOT NULL AND source_file <> ''",
                    String.class);
            for (String existingFile : existingFiles) {
                if (!currentFiles.contains(existingFile)) {
                    int deleted = jdbcTemplate.update("DELETE FROM love_qa WHERE source_file = ?", existingFile);
                    removed += deleted;
                    log.info("[MySQL-QA] 清理已移除文档 {} 的过期问答 {} 条", existingFile, deleted);
                }
            }
        }

        long elapsed = System.currentTimeMillis() - start;
        ready = true;
        log.info("[MySQL-QA] 知识库文档同步完成：扫描 {} 条，新增 {} 条，删除过期 {} 条，跳过 {} 条，耗时 {} ms",
                scanned, inserted, removed, skipped, elapsed);
        return new SyncResult(scanned, inserted, removed, skipped, elapsed);
    }

    /**
     * 去掉 FAQ 答案开头的 "答：" / "答:" 前缀
     */
    private String stripAnswerPrefix(String answer) {
        if (answer.startsWith("答：")) {
            return answer.substring(2).strip();
        }
        if (answer.startsWith("答:")) {
            return answer.substring(2).strip();
        }
        return answer;
    }

    /**
     * 按关键词/全文匹配通用问答，返回可作为降级上下文的 Document 列表
     */
    public List<Document> searchByKeyword(String query, int limit) {
        if (!ready || query == null || query.isBlank()) {
            return List.of();
        }
        long start = System.currentTimeMillis();
        try {
            List<Map<String, Object>> rows = null;
            String mode = "keyword";

            if (fullTextEnabled) {
                try {
                    rows = jdbcTemplate.queryForList("""
                            SELECT question, answer, category, source_file,
                                   MATCH(question, answer) AGAINST (? IN NATURAL LANGUAGE MODE) AS score
                            FROM love_qa
                            WHERE MATCH(question, answer) AGAINST (? IN NATURAL LANGUAGE MODE)
                            ORDER BY score DESC
                            LIMIT ?
                            """, query, query, limit);
                    if (rows != null && !rows.isEmpty()) {
                        mode = "fulltext";
                    }
                } catch (Exception e) {
                    log.warn("[MySQL-QA] 全文检索异常，回退关键词打分: {}", e.getMessage());
                }
            }

            if (rows == null || rows.isEmpty()) {
                rows = searchByTokens(query, limit);
                mode = "keyword";
            }

            long elapsed = System.currentTimeMillis() - start;
            if (rows.isEmpty()) {
                log.info("[MySQL-QA] 未命中，问题=\"{}\"，模式={}，耗时={} ms", query, mode, elapsed);
                return List.of();
            }
            List<Document> documents = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                documents.add(toDocument(row));
            }
            log.info("[MySQL-QA] 命中 {} 条，问题=\"{}\"，模式={}，耗时={} ms，最高分={}",
                    documents.size(), query, mode, elapsed, rows.get(0).get("score"));
            return documents;
        } catch (Exception e) {
            log.warn("[MySQL-QA] 检索失败，跳过该数据源: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 关键词降级检索：全表拉取后在内存中按二字滑窗 token 打分（与候选人表检索逻辑一致）
     */
    private List<Map<String, Object>> searchByTokens(String query, int limit) {
        List<String> tokens = extractTokens(query);
        if (tokens.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT question, answer, category, source_file FROM love_qa");
        List<Map<String, Object>> scored = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String text = (str(row, "question") + " " + str(row, "answer")).toLowerCase();
            int score = 0;
            for (String token : tokens) {
                if (text.contains(token)) {
                    score++;
                }
            }
            if (score > 0) {
                Map<String, Object> copy = new HashMap<>(row);
                copy.put("score", score);
                scored.add(copy);
            }
        }
        scored.sort(Comparator.comparingInt((Map<String, Object> row) -> ((Number) row.get("score")).intValue()).reversed());
        log.info("[MySQL-QA] 关键词打分检索，关键词: {}，命中 {} 条", tokens, scored.size());
        return scored.size() > limit ? scored.subList(0, limit) : scored;
    }

    private String cleanHeading(String heading) {
        return HEADING_NUMBER_PREFIX.matcher(heading.strip()).replaceFirst("").strip();
    }

    /**
     * 根据文件名归类，用于检索结果展示与后续按分类过滤
     */
    private String resolveCategory(String filename) {
        if (filename.contains("单身")) {
            return "单身";
        }
        if (filename.contains("已婚")) {
            return "已婚";
        }
        if (filename.contains("相亲")) {
            return "相亲";
        }
        if (filename.contains("表白") || filename.contains("邀约")) {
            return "表白邀约";
        }
        if (filename.contains("沟通")) {
            return "沟通";
        }
        if (filename.contains("矛盾") || filename.contains("吵架")) {
            return "矛盾吵架";
        }
        if (filename.contains("约会")) {
            return "约会";
        }
        if (filename.contains("恋爱篇")) {
            return "恋爱问答";
        }
        return "通用";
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
     * 中文按二字滑窗切词 + 英文/数字整词，过滤停用词与重复项
     */
    private List<String> extractTokens(String query) {
        String cleaned = query.replaceAll("[\\p{Punct}，。！？；：、“”‘’（）【】《》\\s]+", " ");
        Set<String> tokens = new LinkedHashSet<>();
        for (String segment : cleaned.split("\\s+")) {
            if (segment.isEmpty()) {
                continue;
            }
            if (segment.matches(".*[\\u4e00-\\u9fa5].*")) {
                for (int i = 0; i + 2 <= segment.length(); i++) {
                    String bigram = segment.substring(i, i + 2);
                    if (!STOP_TOKENS.contains(bigram) && bigram.matches("[\\u4e00-\\u9fa5]{2}")) {
                        tokens.add(bigram);
                    }
                }
            } else if (segment.length() >= 2) {
                tokens.add(segment.toLowerCase());
            }
        }
        return new ArrayList<>(tokens);
    }

    private Document toDocument(Map<String, Object> row) {
        String question = str(row, "question");
        String answer = str(row, "answer");
        String category = str(row, "category");
        String sourceFile = str(row, "source_file");
        String text = "问题：" + question + "\n答案：" + answer;
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("filename", sourceFile);
        metadata.put("storage", "mysql-qa");
        metadata.put("doc_type", "qa");
        metadata.put("category", category);
        metadata.put("question", question);
        metadata.put("score", row.get("score"));
        return new Document(text, metadata);
    }

    private String str(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? "" : value.toString();
    }

    public int count() {
        if (!ready) {
            // 初始化未完成时也尽量返回真实条数，失败返回 0
            try {
                Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM love_qa", Integer.class);
                return count == null ? 0 : count;
            } catch (Exception e) {
                return 0;
            }
        }
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM love_qa", Integer.class);
        return count == null ? 0 : count;
    }

    public boolean isReady() {
        return ready;
    }

    public boolean isFullTextEnabled() {
        return fullTextEnabled;
    }

    private record QaEntry(String question, String answer, String category,
                           String sourceFile, String contentHash) {
    }

    /**
     * 文档同步结果：扫描/新增/删除过期/跳过/耗时
     */
    public record SyncResult(int scanned, int inserted, int removed, int skipped, long elapsedMs) {
    }
}
