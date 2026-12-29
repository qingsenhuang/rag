package com.huang.aiagent.chatmemory.shortterm;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import lombok.extern.slf4j.Slf4j;
import org.objenesis.strategy.StdInstantiatorStrategy;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 基于 PostgreSQL 的短期对话记忆（替代原 FileBasedChatMemory 文件方案）：
 * 按 conversationId（chatId__身份）分桶存储原始消息；
 * 每个会话写入时自动清理超出轮数上限的最旧消息，读取时按时间顺序返回并按 token 预算截断。
 */
@Component
@Slf4j
public class PgChatMemory implements ChatMemory {

    private final JdbcTemplate jdbcTemplate;
    // token 预算：每次读取最多注入的历史消息 token 数，避免旧历史无限增长
    private final int maxTokens;
    // 每个会话最多保留的消息条数（按轮数换算，1 轮 ≈ user + assistant 2 条消息）
    private final int maxMessages;

    // Kryo 非线程安全，使用 ThreadLocal 为每个线程维护独立实例
    private static final ThreadLocal<Kryo> KRYO = ThreadLocal.withInitial(() -> {
        Kryo kryo = new Kryo();
        kryo.setRegistrationRequired(false);
        kryo.setInstantiatorStrategy(new StdInstantiatorStrategy());
        return kryo;
    });

    public PgChatMemory(JdbcTemplate jdbcTemplate,
                        @Value("${app.memory.short-term.max-tokens:4000}") int maxTokens,
                        @Value("${app.memory.short-term.max-rounds:25}") int maxRounds) {
        this.jdbcTemplate = jdbcTemplate;
        this.maxTokens = maxTokens;
        this.maxMessages = Math.max(1, maxRounds * 2);
    }

    // 短期记忆消息表 chat_memory_message 改为手动建表，不再在应用启动时自动创建（SQL 见交付说明）
    // message_bytes 是唯一权威数据（Kryo 序列化的原始 Message），表内不再冗余存储可读文本 content

    /**
     * 追加消息到指定会话的短期记忆
     */
    @Override
    public void add(String conversationId, List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO chat_memory_message (conversation_id, message_type, message_bytes) "
                + "VALUES (?, ?, ?)";
        List<Object[]> args = new ArrayList<>(messages.size());
        for (Message message : messages) {
            args.add(new Object[]{
                    conversationId,
                    message.getMessageType().name(),
                    serialize(message)
            });
        }
        jdbcTemplate.batchUpdate(sql, args);
        log.info("会话 [{}] 写入 {} 条消息到 PostgreSQL 短期记忆", conversationId, messages.size());
        // 写入后立即清理超出轮数上限的最旧消息，无需额外定时任务
        pruneOldMessages(conversationId);
    }

    /**
     * 清理指定会话超出轮数上限的最旧消息，仅保留最近 maxMessages 条
     */
    private void pruneOldMessages(String conversationId) {
        String pruneSql = """
                DELETE FROM chat_memory_message
                WHERE conversation_id = ?
                  AND id < (
                      SELECT id FROM chat_memory_message
                      WHERE conversation_id = ?
                      ORDER BY id DESC
                      OFFSET ? LIMIT 1
                  )
                """;
        int deleted = jdbcTemplate.update(pruneSql, conversationId, conversationId, maxMessages);
        if (deleted > 0) {
            log.info("会话 [{}] 超出最近 {} 条消息上限，清理最旧 {} 条消息", conversationId, maxMessages, deleted);
        }
    }

    /**
     * 读取指定会话的短期记忆：按 token 预算从最新消息向前截取
     */
    @Override
    public List<Message> get(String conversationId) {
        String sql = "SELECT message_bytes FROM chat_memory_message WHERE conversation_id = ? ORDER BY id";
        List<Message> allMessages = jdbcTemplate.query(sql, (rs, rowNum) -> {
            try {
                return deserialize(rs.getBytes("message_bytes"));
            } catch (Exception e) {
                log.error("会话 [{}] 反序列化短期记忆消息失败: {}", conversationId, e.getMessage(), e);
                return null;
            }
        }, conversationId);
        allMessages = allMessages.stream().filter(Objects::nonNull).toList();
        if (allMessages.isEmpty()) {
            log.info("会话 [{}] 读取短期记忆 0 条", conversationId);
            return List.of();
        }
        // 读取时再按条数上限兜底截取，防止历史数据或异常写入超过上限
        if (allMessages.size() > maxMessages) {
            allMessages = allMessages.subList(allMessages.size() - maxMessages, allMessages.size());
        }
        return trimToTokenBudget(conversationId, allMessages);
    }

    /**
     * 清空指定会话的短期记忆
     */
    @Override
    public void clear(String conversationId) {
        int deleted = jdbcTemplate.update("DELETE FROM chat_memory_message WHERE conversation_id = ?", conversationId);
        log.info("会话 [{}] 清空 PostgreSQL 短期记忆，删除 {} 条", conversationId, deleted);
    }

    /**
     * 清空某个会话下所有身份分桶的短期记忆（仅手动清空会话时调用）
     *
     * @param chatId 原始会话 ID（不含身份分桶后缀）
     */
    public void clearAllForChat(String chatId) {
        if (chatId == null || chatId.isBlank()) {
            return;
        }
        String prefix = chatId + "__";
        int deleted = jdbcTemplate.update(
                "DELETE FROM chat_memory_message WHERE conversation_id = ? OR left(conversation_id, ?) = ?",
                chatId, prefix.length(), prefix);
        log.info("会话 [{}] 清空全部身份分桶的 PostgreSQL 短期记忆，删除 {} 条", chatId, deleted);
    }

    /**
     * 按 token 预算从最新消息向前截取窗口（超出预算的更早消息不再注入本次上下文）；
     * 即使最新一条超预算也保留，避免当前上下文完全丢失
     */
    private List<Message> trimToTokenBudget(String conversationId, List<Message> allMessages) {
        int totalTokens = 0;
        int start = allMessages.size();
        for (int i = allMessages.size() - 1; i >= 0; i--) {
            int tokens = estimateTokens(allMessages.get(i));
            if (start < allMessages.size() && totalTokens + tokens > maxTokens) {
                break;
            }
            totalTokens += tokens;
            start = i;
        }
        List<Message> windowMessages = new ArrayList<>(allMessages.subList(start, allMessages.size()));
        log.info("会话 [{}] 读取短期记忆 {} 条，token 预算 {}，实际返回 {} 条（估算 {} token）",
                conversationId, allMessages.size(), maxTokens, windowMessages.size(), totalTokens);
        return windowMessages;
    }

    /**
     * 估算单条消息 token 数：消息结构固定开销 + 文本内容估算
     */
    private int estimateTokens(Message message) {
        int tokens = 4;
        String text = message.getText();
        if (text != null && !text.isEmpty()) {
            tokens += estimateTokens(text);
        }
        return tokens;
    }

    /**
     * 粗略估算文本 token 数：中文等 CJK 字符按 1 字 ≈ 1 token，其他字符按 4 字符 ≈ 1 token
     */
    private int estimateTokens(String text) {
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x2E80) {
                cjk++;
            } else {
                other++;
            }
        }
        return cjk + (other + 3) / 4;
    }

    private byte[] serialize(Message message) {
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream();
             Output output = new Output(bos)) {
            KRYO.get().writeClassAndObject(output, message);
            output.flush();
            return bos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("序列化短期记忆消息失败", e);
        }
    }

    private Message deserialize(byte[] bytes) {
        try (Input input = new Input(new ByteArrayInputStream(bytes))) {
            return (Message) KRYO.get().readClassAndObject(input);
        }
    }
}
