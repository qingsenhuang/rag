package com.huang.aiagent.conversation;

import com.huang.aiagent.chatmemory.shortterm.ChatStatusManager;
import com.huang.aiagent.chatmemory.shortterm.PgChatMemory;
import com.huang.aiagent.common.ResultCode;
import com.huang.aiagent.conversation.ConversationDtos.ConversationDetail;
import com.huang.aiagent.conversation.ConversationDtos.ConversationMessage;
import com.huang.aiagent.conversation.ConversationDtos.ConversationSummary;
import com.huang.aiagent.conversation.ConversationDtos.CreateConversationRequest;
import com.huang.aiagent.exception.BusinessException;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 会话服务：负责侧边栏历史会话的增删改查，以及对话过程中用户/助手消息的落库。
 * 会话表由外部手动创建，这里不做任何建表初始化。
 */
@Service
@Slf4j
public class ConversationService {

    private static final String DEFAULT_USER_ID = "default";
    private static final String DEFAULT_TITLE = "新对话";
    private static final int MAX_TITLE_LENGTH = 200;
    private static final int MAX_ID_LENGTH = 64;

    private final ConversationRepository repository;

    @Resource
    private PgChatMemory pgChatMemory;

    @Resource
    private ChatStatusManager chatStatusManager;

    public ConversationService(ConversationRepository repository) {
        this.repository = repository;
    }

    public List<ConversationSummary> list(String appType, String userId, String keyword, int page, int size) {
        String app = normalizeAppType(appType);
        String user = normalizeUserId(userId);
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 200);
        int offset = (safePage - 1) * safeSize;
        return repository.list(app, user, keyword, safeSize, offset).stream()
                .map(row -> new ConversationSummary(
                        row.id(),
                        row.appType(),
                        row.userId(),
                        safeTitle(row.title()),
                        truncate(row.lastMessage(), 120),
                        row.createdAt(),
                        row.updatedAt()))
                .toList();
    }

    public ConversationDetail create(CreateConversationRequest request) {
        if (request == null) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请求体不能为空");
        }
        String appType = normalizeAppType(request.appType());
        String userId = normalizeUserId(request.userId());
        String id = request.id() == null || request.id().isBlank()
                ? generateId(appType)
                : request.id().trim();
        if (id.length() > MAX_ID_LENGTH) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "会话 ID 长度不能超过 " + MAX_ID_LENGTH);
        }
        Optional<ConversationRepository.ConversationRow> existing = repository.findById(id);
        if (existing.isPresent()) {
            return toDetail(existing.get());
        }
        String title = request.title() == null || request.title().isBlank()
                ? DEFAULT_TITLE
                : truncate(request.title().trim(), MAX_TITLE_LENGTH);
        repository.insertConversation(id, appType, userId, title);
        ConversationRepository.ConversationRow row = repository.findById(id)
                .orElseThrow(() -> new BusinessException(ResultCode.BUSINESS_ERROR, "创建会话失败"));
        return toDetail(row);
    }

    public ConversationDetail getDetail(String id) {
        ConversationRepository.ConversationRow row = repository.findById(id)
                .orElseThrow(() -> new BusinessException(ResultCode.NOT_FOUND, "会话不存在"));
        return toDetail(row);
    }

    public ConversationSummary rename(String id, String title) {
        if (title == null || title.isBlank()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "会话标题不能为空");
        }
        String normalizedTitle = truncate(title.trim(), MAX_TITLE_LENGTH);
        int updated = repository.updateTitle(id, normalizedTitle);
        if (updated == 0) {
            throw new BusinessException(ResultCode.NOT_FOUND, "会话不存在");
        }
        ConversationRepository.ConversationRow row = repository.findById(id)
                .orElseThrow(() -> new BusinessException(ResultCode.NOT_FOUND, "会话不存在"));
        return new ConversationSummary(
                row.id(), row.appType(), row.userId(), row.title(), null,
                row.createdAt(), row.updatedAt());
    }

    public void delete(String id) {
        ConversationRepository.ConversationRow row = repository.findById(id).orElse(null);
        if (row == null) {
            return;
        }
        repository.deleteMessages(id);
        repository.deleteConversation(id);
        // Love/工具中心复用 LoveApp 的短期记忆与身份状态，删除会话时一并清理
        if ("love".equals(row.appType()) || "tools".equals(row.appType())) {
            try {
                pgChatMemory.clearAllForChat(id);
                chatStatusManager.remove(id);
            } catch (Exception e) {
                log.error("删除会话 [{}] 时清理短期记忆失败: {}", id, e.getMessage(), e);
            }
        }
        log.info("会话 [{}] 已删除（appType={}）", id, row.appType());
    }

    /**
     * 写入用户消息；会话不存在时自动创建，并用首条用户消息生成标题
     */
    public void recordUserMessage(String chatId, String appType, String userId, String content) {
        if (chatId == null || chatId.isBlank() || content == null) {
            return;
        }
        String id = chatId.trim();
        if (id.length() > MAX_ID_LENGTH) {
            log.warn("会话 ID 超过长度限制，跳过持久化: {}", id);
            return;
        }
        String app = normalizeAppType(appType);
        String user = normalizeUserId(userId);
        try {
            Optional<ConversationRepository.ConversationRow> existing = repository.findById(id);
            if (existing.isEmpty()) {
                repository.insertConversation(id, app, user, deriveTitle(content));
            } else {
                repository.updateTitleIfBlank(id, deriveTitle(content));
            }
            repository.insertMessage(id, "user", content, "done");
        } catch (Exception e) {
            log.error("会话 [{}] 持久化用户消息失败: {}", id, e.getMessage(), e);
        }
    }

    /**
     * 写入助手消息；会话不存在时直接跳过（正常流程已由用户消息创建）
     */
    public void recordAssistantMessage(String chatId, String content, String status) {
        if (chatId == null || chatId.isBlank()) {
            return;
        }
        String id = chatId.trim();
        try {
            if (repository.findById(id).isEmpty()) {
                return;
            }
            String normalizedStatus = status == null || status.isBlank() ? "done" : status;
            repository.insertMessage(id, "assistant", content == null ? "" : content, normalizedStatus);
        } catch (Exception e) {
            log.error("会话 [{}] 持久化助手消息失败: {}", id, e.getMessage(), e);
        }
    }

    /**
     * 同步对话场景：同时写入用户消息与助手消息
     */
    public void saveExchange(String chatId, String appType, String userId,
                             String userContent, String assistantContent, String status) {
        recordUserMessage(chatId, appType, userId, userContent);
        recordAssistantMessage(chatId, assistantContent, status);
    }

    private ConversationDetail toDetail(ConversationRepository.ConversationRow row) {
        List<ConversationMessage> messages = repository.listMessages(row.id()).stream()
                .map(message -> new ConversationMessage(
                        message.id(),
                        message.role(),
                        message.content(),
                        message.status(),
                        message.meta(),
                        message.createdAt()))
                .toList();
        return new ConversationDetail(
                row.id(), row.appType(), row.userId(), safeTitle(row.title()),
                row.createdAt(), row.updatedAt(), messages);
    }

    private String normalizeAppType(String appType) {
        if (appType == null || appType.isBlank()) {
            return "default";
        }
        String value = appType.trim().toLowerCase();
        return value.length() > 32 ? value.substring(0, 32) : value;
    }

    private String normalizeUserId(String userId) {
        if (userId == null || userId.isBlank()) {
            return DEFAULT_USER_ID;
        }
        String value = userId.trim();
        return value.length() > 64 ? value.substring(0, 64) : value;
    }

    private String safeTitle(String title) {
        return title == null || title.isBlank() ? DEFAULT_TITLE : title;
    }

    private String deriveTitle(String content) {
        if (content == null) {
            return DEFAULT_TITLE;
        }
        String singleLine = content.replaceAll("\\s+", " ").trim();
        if (singleLine.isEmpty()) {
            return DEFAULT_TITLE;
        }
        return singleLine.length() > 24 ? singleLine.substring(0, 24) + "…" : singleLine;
    }

    private String truncate(String text, int maxLength) {
        if (text == null) {
            return null;
        }
        String value = text.trim();
        return value.length() > maxLength ? value.substring(0, maxLength) : value;
    }

    private String generateId(String appType) {
        String id = appType + "-" + UUID.randomUUID();
        return id.length() > MAX_ID_LENGTH ? UUID.randomUUID().toString() : id;
    }
}
