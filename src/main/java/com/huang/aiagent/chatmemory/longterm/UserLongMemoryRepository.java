package com.huang.aiagent.chatmemory.longterm;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 用户长期记忆数据访问层，基于 PostgreSQL 表 user_long_memory
 * 负责：写入/去重、按用户+身份向量召回、召回统计更新、身份切换归档、失效标记
 */
@Repository
@Slf4j
public class UserLongMemoryRepository {

    private final JdbcTemplate jdbcTemplate;

    public UserLongMemoryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 向量召回的命中结果：长期记忆 + 与查询问题的余弦相似度
     */
    public record MemoryHit(UserLongMemory memory, double similarity) {
    }

    private static final RowMapper<UserLongMemory> MEMORY_ROW_MAPPER = new RowMapper<>() {
        @Override
        public UserLongMemory mapRow(ResultSet rs, int rowNum) throws SQLException {
            return UserLongMemory.builder()
                    .id(rs.getLong("id"))
                    .userId(rs.getString("user_id"))
                    .identityStatus(rs.getString("identity_status"))
                    .category(rs.getString("category"))
                    .content(rs.getString("content"))
                    .contentHash(rs.getString("content_hash"))
                    .sourceChatId(rs.getString("source_chat_id"))
                    .importance(rs.getInt("importance"))
                    .metadata(rs.getString("metadata"))
                    .accessCount(rs.getInt("access_count"))
                    .lastAccessedAt(toInstant(rs.getTimestamp("last_accessed_at")))
                    .status(rs.getString("status"))
                    .createdAt(toInstant(rs.getTimestamp("created_at")))
                    .updatedAt(toInstant(rs.getTimestamp("updated_at")))
                    .build();
        }
    };

    /**
     * 写入长期记忆；按 (user_id, content_hash) 唯一约束去重
     * 重复内容不新增行，而是刷新内容/向量/来源，并取更高的 importance，同时恢复为 active
     *
     * @param memory    长期记忆（不需要 id、accessCount、时间字段）
     * @param embedding 记忆内容向量，维度必须为 1536
     */
    public void upsert(UserLongMemory memory, float[] embedding) {
        String sql = """
                INSERT INTO user_long_memory
                    (user_id, identity_status, category, content, content_hash, embedding,
                     source_chat_id, importance, metadata, status)
                VALUES (?, ?, ?, ?, ?, ?::vector, ?, ?, ?::jsonb, ?)
                ON CONFLICT (user_id, content_hash) DO UPDATE SET
                    identity_status = EXCLUDED.identity_status,
                    category = EXCLUDED.category,
                    content = EXCLUDED.content,
                    embedding = EXCLUDED.embedding,
                    source_chat_id = EXCLUDED.source_chat_id,
                    importance = GREATEST(user_long_memory.importance, EXCLUDED.importance),
                    metadata = EXCLUDED.metadata,
                    status = 'active'
                """;
        String metadata = (memory.metadata() == null || memory.metadata().isBlank()) ? "{}" : memory.metadata();
        String status = (memory.status() == null || memory.status().isBlank()) ? "active" : memory.status();
        jdbcTemplate.update(sql,
                memory.userId(),
                memory.identityStatus(),
                memory.category(),
                memory.content(),
                memory.contentHash(),
                toVectorLiteral(embedding),
                memory.sourceChatId(),
                memory.importance(),
                metadata,
                status);
        log.info("[长期记忆] 写入/更新记忆成功：user_id={}，category={}，importance={}，hash={}",
                memory.userId(), memory.category(), memory.importance(),
                memory.contentHash() == null ? "null" : memory.contentHash().substring(0, Math.min(8, memory.contentHash().length())));
    }

    /**
     * 按用户 + 身份 + 问题向量召回长期记忆
     * 过滤条件：status=active；identity_status 匹配当前身份或为空；相似度不低于阈值
     *
     * @param userId          用户标识
     * @param identityStatus  当前身份（可为空，为空时仅召回未标记身份的通用记忆，避免跨身份召回）
     * @param queryEmbedding  用户问题的向量
     * @param topK            最多返回条数
     * @param similarityThreshold 余弦相似度阈值（如 0.6）
     * @return 按相似度从高到低排序的命中列表
     */
    public List<MemoryHit> search(String userId, String identityStatus, float[] queryEmbedding,
                                  int topK, double similarityThreshold) {
        String vectorLiteral = toVectorLiteral(queryEmbedding);
        StringBuilder sql = new StringBuilder("""
                SELECT id, user_id, identity_status, category, content, content_hash, source_chat_id,
                       importance, metadata::text AS metadata, access_count, last_accessed_at, status,
                       created_at, updated_at,
                       1 - (embedding <=> ?::vector) AS similarity
                FROM user_long_memory
                WHERE user_id = ?
                  AND status = 'active'
                  AND 1 - (embedding <=> ?::vector) >= ?
                """);
        List<Object> args = new ArrayList<>();
        args.add(vectorLiteral);
        args.add(userId);
        args.add(vectorLiteral);
        args.add(similarityThreshold);
        // 指定了身份时，只召回该身份或未标记身份的长期记忆，避免单身期记忆影响其他身份
        if (identityStatus != null && !identityStatus.isBlank()) {
            sql.append(" AND (identity_status = ? OR identity_status IS NULL)");
            args.add(identityStatus);
        } else {
            // 身份未知时仅召回未标记身份的通用记忆，避免无过滤导致其他身份的 active 记忆被召回
            sql.append(" AND identity_status IS NULL");
        }
        sql.append(" ORDER BY embedding <=> ?::vector LIMIT ?");
        args.add(vectorLiteral);
        args.add(topK);

        List<MemoryHit> hits = jdbcTemplate.query(sql.toString(), (rs, rowNum) -> new MemoryHit(
                MEMORY_ROW_MAPPER.mapRow(rs, rowNum),
                rs.getDouble("similarity")), args.toArray());
        log.info("[长期记忆] 向量召回完成：user_id={}，identity={}，命中 {} 条，阈值={}，topK={}",
                userId, identityStatus, hits.size(), similarityThreshold, topK);
        return hits;
    }

    /**
     * 按 id 更新已有记忆（冲突处理中的 UPDATE 操作）
     * 仅允许更新属于该用户的记录，并把状态恢复为 active
     */
    public int updateById(Long id, String userId, String category, String content, String contentHash,
                          float[] embedding, int importance, String sourceChatId) {
        String sql = """
                UPDATE user_long_memory
                SET category = ?,
                    content = ?,
                    content_hash = ?,
                    embedding = ?::vector,
                    importance = ?,
                    source_chat_id = ?,
                    status = 'active',
                    updated_at = now()
                WHERE id = ? AND user_id = ?
                """;
        int updated = jdbcTemplate.update(sql,
                category,
                content,
                contentHash,
                toVectorLiteral(embedding),
                importance,
                sourceChatId,
                id,
                userId);
        log.info("[长期记忆] 更新记忆：id={}，user_id={}，更新 {} 行", id, userId, updated);
        return updated;
    }

    /**
     * 按 id + 用户校验后标记记忆失效（冲突处理中的 DELETE 操作，软删除保留可追溯）
     */
    public int invalidateByIdAndUser(Long memoryId, String userId) {
        int updated = jdbcTemplate.update(
                "UPDATE user_long_memory SET status = 'invalid', updated_at = now() WHERE id = ? AND user_id = ? AND status <> 'invalid'",
                memoryId, userId);
        log.info("[长期记忆] 按用户标记记忆失效：id={}，user_id={}，更新 {} 行", memoryId, userId, updated);
        return updated;
    }

    /**
     * 召回命中后累加访问次数并刷新最近访问时间，供后续时间衰减/频次排序使用
     */
    public int incrementAccess(List<Long> memoryIds) {
        if (memoryIds == null || memoryIds.isEmpty()) {
            return 0;
        }
        String sql = "UPDATE user_long_memory SET access_count = access_count + 1, last_accessed_at = now() WHERE id = ?";
        int[] results = jdbcTemplate.batchUpdate(sql,
                memoryIds.stream().map(id -> new Object[]{id}).toList());
        int updated = 0;
        for (int count : results) {
            updated += count;
        }
        log.info("[长期记忆] 更新召回统计：命中 {} 条，实际更新 {} 行", memoryIds.size(), updated);
        return updated;
    }

    /**
     * 身份切换时，将旧身份下仍然 active 的长期记忆归档（保留可追溯，不再参与召回）
     */
    public int archiveByStatus(String userId, String identityStatus) {
        String sql = "UPDATE user_long_memory SET status = 'archived' WHERE user_id = ? AND identity_status = ? AND status = 'active'";
        int updated = jdbcTemplate.update(sql, userId, identityStatus);
        log.info("[长期记忆] 归档旧身份记忆：user_id={}，identity={}，归档 {} 行", userId, identityStatus, updated);
        return updated;
    }

    /**
     * 标记单条记忆失效（事实被新信息推翻时使用）
     */
    public int invalidate(Long memoryId) {
        int updated = jdbcTemplate.update("UPDATE user_long_memory SET status = 'invalid' WHERE id = ?", memoryId);
        log.info("[长期记忆] 标记记忆失效：id={}，更新 {} 行", memoryId, updated);
        return updated;
    }

    /**
     * 查询某个用户的全部长期记忆（调试接口使用，不参与召回）
     */
    public List<UserLongMemory> listByUser(String userId) {
        String sql = """
                SELECT id, user_id, identity_status, category, content, content_hash, source_chat_id,
                       importance, metadata::text AS metadata, access_count, last_accessed_at, status,
                       created_at, updated_at
                FROM user_long_memory
                WHERE user_id = ?
                ORDER BY created_at DESC
                """;
        return jdbcTemplate.query(sql, MEMORY_ROW_MAPPER, userId);
    }

    /**
     * 将 float 向量转成 pgvector 接受的字符串格式，例如 [0.1,0.2,0.3]
     */
    public static String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        return sb.append(']').toString();
    }

    private static Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
