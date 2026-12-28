package com.huang.aiagent.chatmemory.longterm;

import lombok.Builder;

import java.time.Instant;

/**
 * 用户长期记忆实体，对应 PostgreSQL 表 user_long_memory
 * 一条记录代表一条可被语义召回的长期记忆（偏好、经历、雷点、重要信息等）
 */
@Builder
public record UserLongMemory(
        Long id,
        String userId,              // 用户标识
        String identityStatus,      // 身份：单身/恋爱/已婚，可为空
        String category,            // 分类：偏好/经历/雷点/重要信息
        String content,             // 记忆内容（自然语言）
        String contentHash,         // 内容 SHA-256，用于去重
        String sourceChatId,        // 来源会话 ID
        int importance,             // 重要程度 1~5
        String metadata,            // JSONB 字符串，默认 "{}"
        int accessCount,            // 召回次数
        Instant lastAccessedAt,     // 最近一次召回时间
        String status,              // 记录状态：default/active/archived/invalid
        Instant createdAt,
        Instant updatedAt
) {
}
