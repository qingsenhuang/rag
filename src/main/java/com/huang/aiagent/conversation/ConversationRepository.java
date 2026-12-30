package com.huang.aiagent.conversation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 会话与消息持久化数据访问层（基于已手动创建的 ai_conversation / ai_conversation_message 表）
 */
@Repository
public class ConversationRepository {

    private final JdbcTemplate jdbcTemplate;

    public ConversationRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<ConversationRow> findById(String id) {
        List<ConversationRow> rows = jdbcTemplate.query(
                "SELECT id, app_type, user_id, title, created_at, updated_at "
                        + "FROM ai_conversation WHERE id = ?",
                (rs, rowNum) -> new ConversationRow(
                        rs.getString("id"),
                        rs.getString("app_type"),
                        rs.getString("user_id"),
                        rs.getString("title"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)),
                id);
        return rows.stream().findFirst();
    }

    public List<SummaryRow> list(String appType, String userId, String keyword, int limit, int offset) {
        String baseSql = """
                SELECT c.id, c.app_type, c.user_id, c.title, c.created_at, c.updated_at,
                       (SELECT m.content FROM ai_conversation_message m
                        WHERE m.conversation_id = c.id
                        ORDER BY m.id DESC LIMIT 1) AS last_message
                FROM ai_conversation c
                WHERE c.app_type = ? AND c.user_id = ?
                """;
        if (keyword == null || keyword.isBlank()) {
            String sql = baseSql + " ORDER BY c.updated_at DESC LIMIT ? OFFSET ?";
            return jdbcTemplate.query(sql, (rs, rowNum) -> mapSummary(rs),
                    appType, userId, limit, offset);
        }
        String like = "%" + keyword.trim() + "%";
        String sql = baseSql + """
                  AND (COALESCE(c.title, '') ILIKE ? OR EXISTS (
                      SELECT 1 FROM ai_conversation_message m2
                      WHERE m2.conversation_id = c.id AND m2.content ILIKE ?
                  ))
                ORDER BY c.updated_at DESC LIMIT ? OFFSET ?
                """;
        return jdbcTemplate.query(sql, (rs, rowNum) -> mapSummary(rs),
                appType, userId, like, like, limit, offset);
    }

    public void insertConversation(String id, String appType, String userId, String title) {
        jdbcTemplate.update(
                "INSERT INTO ai_conversation (id, app_type, user_id, title, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, now(), now()) ON CONFLICT (id) DO NOTHING",
                id, appType, userId, title);
    }

    public void insertMessage(String conversationId, String role, String content, String status) {
        jdbcTemplate.update(
                "INSERT INTO ai_conversation_message (conversation_id, role, content, status, created_at) "
                        + "VALUES (?, ?, ?, ?, now())",
                conversationId, role, content, status);
        touch(conversationId);
    }

    public void touch(String conversationId) {
        jdbcTemplate.update("UPDATE ai_conversation SET updated_at = now() WHERE id = ?", conversationId);
    }

    public void updateTitleIfBlank(String id, String title) {
        jdbcTemplate.update(
                "UPDATE ai_conversation SET title = ?, updated_at = now() "
                        + "WHERE id = ? AND (title IS NULL OR btrim(title) = '' OR title = '新对话')",
                title, id);
    }

    public int updateTitle(String id, String title) {
        return jdbcTemplate.update(
                "UPDATE ai_conversation SET title = ?, updated_at = now() WHERE id = ?",
                title, id);
    }

    public List<MessageRow> listMessages(String conversationId) {
        return jdbcTemplate.query(
                "SELECT id, role, content, status, meta::text AS meta, created_at "
                        + "FROM ai_conversation_message WHERE conversation_id = ? ORDER BY id ASC",
                (rs, rowNum) -> new MessageRow(
                        rs.getLong("id"),
                        rs.getString("role"),
                        rs.getString("content"),
                        rs.getString("status"),
                        rs.getString("meta"),
                        rs.getObject("created_at", OffsetDateTime.class)),
                conversationId);
    }

    public void deleteMessages(String conversationId) {
        jdbcTemplate.update("DELETE FROM ai_conversation_message WHERE conversation_id = ?", conversationId);
    }

    public void deleteConversation(String id) {
        jdbcTemplate.update("DELETE FROM ai_conversation WHERE id = ?", id);
    }

    private SummaryRow mapSummary(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new SummaryRow(
                rs.getString("id"),
                rs.getString("app_type"),
                rs.getString("user_id"),
                rs.getString("title"),
                rs.getString("last_message"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    public record ConversationRow(String id, String appType, String userId, String title,
                                  OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    public record SummaryRow(String id, String appType, String userId, String title, String lastMessage,
                             OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    public record MessageRow(Long id, String role, String content, String status, String meta,
                             OffsetDateTime createdAt) {
    }
}
