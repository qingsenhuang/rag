package com.huang.aiagent.mysql;

import com.huang.aiagent.rag.LoveAppDocumentLoader;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MySQL 候选人结构化表仓储
 * 服务于恋爱对象推荐链路：从 candidate_info 表按关键词/列表查询候选人档案
 */
@Component
@Slf4j
public class MysqlCandidateRepository {

    /**
     * 关键词检索时忽略的常见二字停用词，避免"我的""喜欢"之类词误命中
     */
    private static final Set<String> STOP_TOKENS = Set.of(
            "我的", "我是", "喜欢", "希望", "对方", "一个", "什么", "怎么", "可以", "能够",
            "想要", "比较", "一起", "有点", "不要", "就是", "这样", "那样", "觉得", "如果",
            "或者", "还有", "但是", "也是", "是否", "有没", "没有", "适合", "推荐", "帮我"
    );

    private final JdbcTemplate jdbcTemplate;
    private final LoveAppDocumentLoader documentLoader;

    /**
     * 初始化是否成功；失败时不阻塞应用启动，只是跳过 MySQL 降级
     */
    private volatile boolean ready = false;

    public MysqlCandidateRepository(MysqlJdbcProvider mysqlJdbcProvider,
                                    LoveAppDocumentLoader documentLoader) {
        this.documentLoader = documentLoader;
        // 连接池统一由 MysqlJdbcProvider 管理（与原自建 HikariDataSource 配置一致，连接失败不阻塞启动）
        this.jdbcTemplate = mysqlJdbcProvider.jdbcTemplate();
    }

    @PostConstruct
    public void init() {
        long start = System.currentTimeMillis();
        try {
            ensureTable();
            ensureGenderColumn();
            ensureIndexes();
            syncFromMarkdown();
            syncMissingGender();
            ready = true;
            log.info("[MySQL-Candidate] candidate_info 初始化完成，候选资料共 {} 条，耗时 {} ms",
                    count(), System.currentTimeMillis() - start);
        } catch (Exception e) {
            ready = false;
            log.error("MySQL candidate_info 初始化失败，混合检索降级将跳过 MySQL: {}", e.getMessage(), e);
        }
    }

    /**
     * 按关键词匹配候选人，返回可作为 RAG 上下文的 Document 列表
     */
    public List<Document> searchByKeyword(String query, int limit) {
        if (!ready || query == null || query.isBlank()) {
            return List.of();
        }
        List<String> tokens = extractTokens(query);
        if (tokens.isEmpty()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT * FROM candidate_info");
            List<ScoredCandidate> scored = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                int score = scoreRow(row, tokens);
                if (score > 0) {
                    scored.add(new ScoredCandidate(row, score));
                }
            }
            if (scored.isEmpty()) {
                log.info("MySQL 关键词检索未命中，关键词: {}", tokens);
                return List.of();
            }
            scored.sort(Comparator.comparingInt(ScoredCandidate::score).reversed());
            log.info("MySQL 关键词检索命中 {} 条，关键词: {}，最高分: {}",
                    scored.size(), tokens, scored.get(0).score());
            return scored.stream()
                    .limit(limit)
                    .map(scoredCandidate -> toDocument(scoredCandidate.row(), scoredCandidate.score()))
                    .toList();
        } catch (Exception e) {
            log.warn("MySQL 关键词检索失败，跳过该数据源: {}", e.getMessage());
            return List.of();
        }
    }

    private void ensureTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS candidate_info (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    name VARCHAR(50) NOT NULL,
                    gender VARCHAR(10) COMMENT '性别',
                    age INT,
                    constellation VARCHAR(50),
                    occupation VARCHAR(100),
                    education VARCHAR(50),
                    height VARCHAR(30),
                    personality TEXT,
                    hobbies TEXT,
                    schedule TEXT,
                    diet TEXT,
                    love_view TEXT,
                    ideal_type TEXT,
                    source_file VARCHAR(200),
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    /**
     * 从 classpath:document/*.md 解析候选人资料并与 candidate_info 对齐：
     * 删除当前文档中已不存在的旧候选人（如旧版 candidate_XX.md 遗留数据），新增或更新当前文档中的候选人
     */
    private void syncFromMarkdown() {
        List<Document> documents = documentLoader.loadMarkdowns();
        Map<String, Map<String, String>> candidates = new LinkedHashMap<>();
        Map<String, String> sourceFileByCandidate = new HashMap<>();
        for (Document document : documents) {
            Map<String, String> fields = parseFields(document.getText());
            String name = fields.get("姓名");
            if (name == null || name.isBlank()) {
                // MarkdownDocumentReader 按 ## 切片，每片应含"姓名"字段；不含标题的碎片跳过
                continue;
            }
            candidates.put(name, fields);
            sourceFileByCandidate.put(name,
                    String.valueOf(document.getMetadata().getOrDefault("filename", "")));
        }
        if (candidates.isEmpty()) {
            log.warn("[MySQL-Candidate] 未从 Markdown 解析到候选人，跳过同步");
            return;
        }

        // 清理当前文档中已不存在的旧候选人
        List<Map<String, Object>> existingRows = jdbcTemplate.queryForList("SELECT id, name FROM candidate_info");
        int removed = 0;
        for (Map<String, Object> row : existingRows) {
            String existingName = str(row, "name");
            if (!candidates.containsKey(existingName)) {
                removed += jdbcTemplate.update("DELETE FROM candidate_info WHERE id = ?", row.get("id"));
            }
        }

        int inserted = 0;
        int updated = 0;
        for (Map.Entry<String, Map<String, String>> entry : candidates.entrySet()) {
            String name = entry.getKey();
            Map<String, String> fields = entry.getValue();
            Integer age = parseAge(fields.get("年龄"));
            String sourceFile = sourceFileByCandidate.get(name);
            if (existsByName(name)) {
                updated += jdbcTemplate.update("""
                                UPDATE candidate_info SET gender = ?, age = ?, constellation = ?, occupation = ?,
                                    education = ?, height = ?, personality = ?, hobbies = ?, schedule = ?,
                                    diet = ?, love_view = ?, ideal_type = ?, source_file = ?
                                WHERE name = ?
                                """,
                        fields.get("性别"), age, fields.get("星座"), fields.get("职业"), fields.get("学历"),
                        fields.get("身高"), fields.get("性格"), fields.get("爱好"), fields.get("作息"),
                        fields.get("饮食偏好"), fields.get("感情观"), fields.get("理想型描述"), sourceFile, name);
            } else {
                jdbcTemplate.update("""
                                INSERT INTO candidate_info
                                    (name, gender, age, constellation, occupation, education, height,
                                     personality, hobbies, schedule, diet, love_view, ideal_type, source_file)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """,
                        name, fields.get("性别"), age, fields.get("星座"), fields.get("职业"), fields.get("学历"),
                        fields.get("身高"), fields.get("性格"), fields.get("爱好"), fields.get("作息"),
                        fields.get("饮食偏好"), fields.get("感情观"), fields.get("理想型描述"), sourceFile);
                inserted++;
            }
        }
        log.info("[MySQL-Candidate] candidate_info 同步完成：文档解析 {} 条，新增 {} 条，更新 {} 条，清理过期 {} 条",
                candidates.size(), inserted, updated, removed);
    }

    /**
     * 兼容已有旧表：旧版 candidate_info 没有 gender 字段，启动时自动 ALTER 补列
     */
    private void ensureGenderColumn() {
        Integer exists = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE()
                  AND table_name = 'candidate_info'
                  AND column_name = 'gender'
                """, Integer.class);
        if (exists == null || exists == 0) {
            jdbcTemplate.execute("ALTER TABLE candidate_info ADD COLUMN gender VARCHAR(10) COMMENT '性别' AFTER name");
            log.info("MySQL candidate_info 已补充 gender 字段");
        }
    }

    /**
     * 为候选人表的常用筛选字段补充索引（性别、年龄、姓名），索引已存在则跳过
     */
    private void ensureIndexes() {
        createIndexIfAbsent("idx_candidate_gender", "CREATE INDEX idx_candidate_gender ON candidate_info (gender)");
        createIndexIfAbsent("idx_candidate_age", "CREATE INDEX idx_candidate_age ON candidate_info (age)");
        createIndexIfAbsent("idx_candidate_name", "CREATE INDEX idx_candidate_name ON candidate_info (name)");
    }

    private void createIndexIfAbsent(String indexName, String ddl) {
        Integer exists = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'candidate_info'
                  AND index_name = ?
                """, Integer.class, indexName);
        if (exists == null || exists == 0) {
            jdbcTemplate.execute(ddl);
            log.info("[MySQL-Candidate] candidate_info 已创建索引 {}", indexName);
        }
    }

    /**
     * 已有数据但 gender 为空时，用 Markdown 文档里的性别回填
     */
    private void syncMissingGender() {
        List<String> names = jdbcTemplate.queryForList(
                "SELECT name FROM candidate_info WHERE gender IS NULL OR gender = ''", String.class);
        if (names.isEmpty()) {
            return;
        }
        Map<String, String> genderByName = new HashMap<>();
        for (Document document : documentLoader.loadMarkdowns()) {
            Map<String, String> fields = parseFields(document.getText());
            String name = fields.get("姓名");
            String gender = fields.get("性别");
            if (name != null && !name.isBlank() && gender != null && !gender.isBlank()) {
                genderByName.putIfAbsent(name, gender);
            }
        }
        int updated = 0;
        for (String name : names) {
            String gender = genderByName.get(name);
            if (gender != null) {
                updated += jdbcTemplate.update("UPDATE candidate_info SET gender = ? WHERE name = ?", gender, name);
            }
        }
        log.info("MySQL candidate_info 回填 gender 字段 {} 条", updated);
    }

    private boolean existsByName(String name) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM candidate_info WHERE name = ?", Integer.class, name);
        return count != null && count > 0;
    }

    private int count() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM candidate_info", Integer.class);
        return count == null ? 0 : count;
    }

    /**
     * 取候选人列表（供推荐接口在没有关键词命中时兜底，全部交给大模型判断）
     */
    public List<Document> listCandidates(int limit) {
        if (!ready) {
            return List.of();
        }
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT * FROM candidate_info ORDER BY id LIMIT ?", limit);
            List<Document> documents = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                documents.add(toDocument(row, 0));
            }
            log.info("[MySQL-Candidate] 列表兜底取候选资料 {} 条", documents.size());
            return documents;
        } catch (Exception e) {
            log.warn("[MySQL-Candidate] 列表查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    public int size() {
        if (!ready) {
            return 0;
        }
        return count();
    }

    public boolean isReady() {
        return ready;
    }

    /**
     * 候选人档案字段名，用于在 MarkdownDocumentReader 将多行合并为空格分隔的单行文本时兜底切分
     */
    private static final List<String> FIELD_KEYS = List.of(
            "姓名", "性别", "年龄", "星座", "职业", "学历", "身高",
            "性格", "爱好", "作息", "饮食偏好", "感情观", "理想型描述");

    private Map<String, String> parseFields(String content) {
        Map<String, String> fields = new HashMap<>();
        if (content == null) {
            return fields;
        }
        for (String line : content.split("\\R")) {
            String stripped = line.strip();
            int index = stripped.indexOf('：');
            if (index < 0) {
                index = stripped.indexOf(':');
            }
            if (index <= 0) {
                continue;
            }
            String key = stripped.substring(0, index).strip();
            String value = stripped.substring(index + 1).strip();
            if (!key.isEmpty() && !value.isEmpty()) {
                fields.put(key, value);
            }
        }
        // MarkdownDocumentReader 可能把同一小节的多行合并成空格分隔的单行文本，
        // 此时按行解析只能得到一条字段，改为按已知字段名正则切分兜底
        if (fields.size() < 2) {
            // 单行解析会把首个冒号后的全部内容当成一个值，这里清空后按字段名重新切分
            fields.clear();
            String keyPattern = String.join("|", FIELD_KEYS);
            Pattern pattern = Pattern.compile(
                    "(" + keyPattern + ")[：:]\\s*(.*?)(?=\\s*(?:" + keyPattern + ")[：:]|$)");
            Matcher matcher = pattern.matcher(content);
            while (matcher.find()) {
                String key = matcher.group(1).strip();
                String value = matcher.group(2).strip();
                if (!key.isEmpty() && !value.isEmpty()) {
                    fields.put(key, value);
                }
            }
        }
        return fields;
    }

    private Integer parseAge(String value) {
        if (value == null) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\\d+").matcher(value);
        return matcher.find() ? Integer.parseInt(matcher.group()) : null;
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

    private int scoreRow(Map<String, Object> row, List<String> tokens) {
        String text = String.join(" ",
                str(row, "name"), str(row, "gender"), str(row, "constellation"), str(row, "occupation"),
                str(row, "education"), str(row, "personality"), str(row, "hobbies"),
                str(row, "schedule"), str(row, "diet"), str(row, "love_view"), str(row, "ideal_type"))
                .toLowerCase();
        int score = 0;
        for (String token : tokens) {
            if (text.contains(token)) {
                score++;
            }
        }
        return score;
    }

    private Document toDocument(Map<String, Object> row, int score) {
        String name = str(row, "name");
        String text = """
                候选人资料（来源：MySQL candidate_info 表）：
                姓名：%s
                性别：%s
                年龄：%s
                星座：%s
                职业：%s
                学历：%s
                身高：%s
                性格：%s
                爱好：%s
                作息：%s
                饮食偏好：%s
                感情观：%s
                理想型描述：%s
                """.formatted(
                name, str(row, "gender"), str(row, "age"), str(row, "constellation"), str(row, "occupation"),
                str(row, "education"), str(row, "height"), str(row, "personality"), str(row, "hobbies"),
                str(row, "schedule"), str(row, "diet"), str(row, "love_view"), str(row, "ideal_type"));
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("filename", "MySQL候选表 - " + name);
        metadata.put("storage", "mysql");
        metadata.put("name", name);
        metadata.put("score", score);
        return new Document(text, metadata);
    }

    private String str(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? "" : value.toString();
    }

    private record ScoredCandidate(Map<String, Object> row, int score) {
    }
}
