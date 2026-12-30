package com.huang.aiagent.conversation;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 会话模块对外 DTO
 */
public final class ConversationDtos {

    private ConversationDtos() {
    }

    public record ConversationSummary(String id, String appType, String userId, String title,
                                      String lastMessage, OffsetDateTime createdAt,
                                      OffsetDateTime updatedAt) {
    }

    public record ConversationMessage(Long id, String role, String content, String status,
                                       String meta, OffsetDateTime createdAt) {
    }

    public record ConversationDetail(String id, String appType, String userId, String title,
                                     OffsetDateTime createdAt, OffsetDateTime updatedAt,
                                     List<ConversationMessage> messages) {
    }

    public record CreateConversationRequest(String id, String appType, String userId, String title) {
    }

    public record RenameConversationRequest(String title) {
    }
}
