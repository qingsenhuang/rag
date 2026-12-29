package com.huang.aiagent.chatmemory.longterm;

import cn.hutool.crypto.digest.DigestUtil;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 长期记忆异步抽取任务表的数据访问层，基于 PostgreSQL 表 memory_extract_task
 * 负责：任务入队（按幂等键去重）、待处理任务查询、抢占、完成标记、失败重试与死信标记
 */
@Repository
@Slf4j
public class MemoryExtractTaskRepository {

    private final JdbcTemplate jdbcTemplate;
    private final int maxRetry;

    public MemoryExtractTaskRepository(JdbcTemplate jdbcTemplate,
                                       @Value("${app.memory.long-term.task-max-retry:3}") int maxRetry) {
        this.jdbcTemplate = jdbcTemplate;
        this.maxRetry = maxRetry;
    }

    /**
     * 应用启动时自动创建任务表与轮询索引，避免手工建表
     */
    @PostConstruct
    public void initSchema() {
        try {
            jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS memory_extract_task (
                        id BIGSERIAL PRIMARY KEY,
                        idempotency_key VARCHAR(128) NOT NULL UNIQUE,
                        user_id VARCHAR(128) NOT NULL,
                        identity_status VARCHAR(32),
                        chat_id VARCHAR(255),
                        user_message TEXT NOT NULL,
                        assistant_message TEXT NOT NULL,
                        status VARCHAR(16) NOT NULL DEFAULT 'pending',
                        retry_count INT NOT NULL DEFAULT 0,
                        max_retry INT NOT NULL DEFAULT 3,
                        next_retry_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        last_error TEXT,
                        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """);
            jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_memory_extract_task_poll "
                    + "ON memory_extract_task (status, next_retry_at)");
            log.info("[长期记忆任务] memory_extract_task 表初始化完成");
        } catch (Exception e) {
            log.error("[长期记忆任务] 初始化任务表失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 写入一条抽取任务（同步落库，保证进程退出后任务不丢失）
     * 使用幂等键防止同一轮对话被重复入队
     */
    public void enqueue(String userId, String identityStatus, String chatId,
                        String userMessage, String assistantMessage) {
        String idempotencyKey = DigestUtil.sha256Hex(String.join("|",
                userId,
                identityStatus == null ? "" : identityStatus,
                chatId == null ? "" : chatId,
                userMessage,
                assistantMessage));
        String sql = """
                INSERT INTO memory_extract_task
                    (idempotency_key, user_id, identity_status, chat_id, user_message, assistant_message, max_retry)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (idempotency_key) DO NOTHING
                """;
        int inserted = jdbcTemplate.update(sql,
                idempotencyKey, userId, identityStatus, chatId, userMessage, assistantMessage, maxRetry);
        log.info("[长期记忆任务] 入队完成：userId={}，chatId={}，是否新增={}", userId, chatId, inserted > 0);
    }

    /**
     * 将超时仍处于 processing 的任务重置为 pending（处理 Worker 异常退出导致的任务卡死）
     */
    public int resetStuckProcessingTasks() {
        return jdbcTemplate.update("""
                UPDATE memory_extract_task
                SET status = 'pending', updated_at = now()
                WHERE status = 'processing' AND updated_at < now() - interval '5 minutes'
                """);
    }

    /**
     * 查询到期的待处理任务（pending 且到达重试时间）
     */
    public List<Task> findDueTasks(int limit) {
        String sql = """
                SELECT id, user_id, identity_status, chat_id, user_message, assistant_message, retry_count, max_retry
                FROM memory_extract_task
                WHERE status = 'pending' AND retry_count < max_retry AND next_retry_at <= now()
                ORDER BY id
                LIMIT ?
                """;
        return jdbcTemplate.query(sql, (rs, rowNum) -> new Task(
                rs.getLong("id"),
                rs.getString("user_id"),
                rs.getString("identity_status"),
                rs.getString("chat_id"),
                rs.getString("user_message"),
                rs.getString("assistant_message"),
                rs.getInt("retry_count"),
                rs.getInt("max_retry")), limit);
    }

    /**
     * 抢占任务：只有仍处于 pending 的任务才能被当前 Worker 处理
     */
    public boolean claim(Long taskId) {
        int updated = jdbcTemplate.update("""
                UPDATE memory_extract_task
                SET status = 'processing', updated_at = now()
                WHERE id = ? AND status = 'pending'
                """, taskId);
        return updated > 0;
    }

    /**
     * 标记任务处理成功
     */
    public void markDone(Long taskId) {
        jdbcTemplate.update("""
                UPDATE memory_extract_task
                SET status = 'done', last_error = NULL, updated_at = now()
                WHERE id = ?
                """, taskId);
    }

    /**
     * 标记任务处理失败：未超过最大重试次数时按退避时间重新入队，超过后标记为 failed（死信）
     */
    public void markFailed(Long taskId, int retryCount, int maxRetry, String error, long backoffSeconds) {
        String truncatedError = truncateError(error);
        if (retryCount >= maxRetry) {
            jdbcTemplate.update("""
                    UPDATE memory_extract_task
                    SET status = 'failed', retry_count = ?, last_error = ?, updated_at = now()
                    WHERE id = ?
                    """, retryCount, truncatedError, taskId);
        } else {
            jdbcTemplate.update("""
                    UPDATE memory_extract_task
                    SET status = 'pending', retry_count = ?, last_error = ?,
                        next_retry_at = now() + (? * interval '1 second'), updated_at = now()
                    WHERE id = ?
                    """, retryCount, truncatedError, backoffSeconds, taskId);
        }
    }

    private String truncateError(String error) {
        if (error == null) {
            return null;
        }
        return error.length() > 1000 ? error.substring(0, 1000) : error;
    }

    /**
     * 抽取任务记录
     */
    public record Task(Long id, String userId, String identityStatus, String chatId,
                       String userMessage, String assistantMessage, int retryCount, int maxRetry) {
    }
}
