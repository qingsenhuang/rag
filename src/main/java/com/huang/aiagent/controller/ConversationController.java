package com.huang.aiagent.controller;

import com.huang.aiagent.common.Result;
import com.huang.aiagent.conversation.ConversationDtos.ConversationDetail;
import com.huang.aiagent.conversation.ConversationDtos.ConversationSummary;
import com.huang.aiagent.conversation.ConversationDtos.CreateConversationRequest;
import com.huang.aiagent.conversation.ConversationDtos.RenameConversationRequest;
import com.huang.aiagent.conversation.ConversationService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 历史会话接口（供前端侧边栏展示、搜索、切换、重命名、删除历史对话）
 */
@RestController
@RequestMapping("/conversations")
public class ConversationController {

    @Resource
    private ConversationService conversationService;

    /**
     * 会话列表：按应用与用户查询，updatedAt 倒序；keyword 可匹配标题或消息内容
     */
    @GetMapping
    public Result<List<ConversationSummary>> list(
            @RequestParam(required = false) String appType,
            @RequestParam(required = false, defaultValue = "default") String userId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "100") int size) {
        return Result.success(conversationService.list(appType, userId, keyword, page, size));
    }

    /**
     * 创建会话（同 id 重复创建时幂等返回已有会话）
     */
    @PostMapping
    public Result<ConversationDetail> create(@RequestBody(required = false) CreateConversationRequest request) {
        return Result.success(conversationService.create(request));
    }

    /**
     * 查询会话详情及完整历史消息
     */
    @GetMapping("/{id}/messages")
    public Result<ConversationDetail> messages(@PathVariable String id) {
        return Result.success(conversationService.getDetail(id));
    }

    /**
     * 重命名会话
     */
    @PatchMapping("/{id}")
    public Result<ConversationSummary> rename(@PathVariable String id,
                                              @RequestBody(required = false) RenameConversationRequest request) {
        return Result.success(conversationService.rename(id, request == null ? null : request.title()));
    }

    /**
     * 删除会话及历史消息（Love/工具中心同时清理短期记忆）
     */
    @DeleteMapping("/{id}")
    public Result<String> delete(@PathVariable String id) {
        conversationService.delete(id);
        return Result.success("会话已删除");
    }
}
