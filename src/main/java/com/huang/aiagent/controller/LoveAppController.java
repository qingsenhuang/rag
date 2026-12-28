package com.huang.aiagent.controller;

import com.huang.aiagent.app.LoveApp;
import com.huang.aiagent.chatmemory.longterm.LongTermMemoryService;
import com.huang.aiagent.chatmemory.longterm.UserLongMemory;
import com.huang.aiagent.common.Result;
import com.huang.aiagent.llm.ChatClientRegistry;
import com.huang.aiagent.service.LoverRecommendService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 恋爱应用接口
 */
@RestController
@RequestMapping("/love")
public class LoveAppController {

    @Resource
    private LoveApp loveApp;

    @Resource
    private ChatClientRegistry chatClientRegistry;

    @Resource
    private LoverRecommendService loverRecommendService;

    @Resource
    private LongTermMemoryService longTermMemoryService;

    /**
     * 查询恋爱应用当前使用的模型及可切换的模型列表
     */
    @GetMapping("/model")
    public Result<Map<String, Object>> currentModel() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("currentModelKey", loveApp.getCurrentModelKey());
        data.put("currentModelName", loveApp.getCurrentModelName());
        data.put("availableModels", chatClientRegistry.listModels());
        return Result.success(data);
    }

    /**
     * 运行时切换恋爱应用内置大模型（模型别名取自 app.ai.models，立即生效，无需重启）
     * 传 default 可恢复为 Spring AI 配置的默认模型
     */
    @PostMapping("/model/switch")
    public Result<String> switchModel(@RequestParam String model) {
        loveApp.switchModel(model);
        return Result.success("模型已切换为: " + model);
    }

    /**
     * 普通对话（用于验证模型切换是否生效，带文件对话记忆）
     * status 为可选身份参数（单身/恋爱/已婚），传入后身份切换时会自动清空旧对话记忆
     * userId 为可选用户标识，用于召回与写入长期记忆（默认 default）
     */
    @GetMapping("/chat")
    public Result<String> chat(@RequestParam String message,
                               @RequestParam(defaultValue = "default") String chatId,
                               @RequestParam(required = false) String status,
                               @RequestParam(defaultValue = "default") String userId) {
        return Result.success(loveApp.doChat(message, chatId, status, userId));
    }

    /**
     * RAG 对话（走 LoveApp 已有的 QuestionAnswerAdvisor 链路，带对话记忆）
     * status 为可选身份参数（单身/恋爱/已婚），不传时按提问关键词自动推断身份
     * userId 为可选用户标识，用于召回与写入长期记忆（默认 default）
     */
    @GetMapping("/rag/chat")
    public Result<String> chatWithRag(@RequestParam String message,
                                      @RequestParam(defaultValue = "default") String chatId,
                                      @RequestParam(required = false) String status,
                                      @RequestParam(defaultValue = "default") String userId) {
        return Result.success(loveApp.doChatWithRag(message, chatId, status, userId));
    }

    /**
     * RAG 对话（带引用标注机制，回答中用 [1][2] 标明检索来源，可与 /rag/chat 并存）
     * status 为可选身份参数（单身/恋爱/已婚），不传时按提问关键词自动推断身份
     * userId 为可选用户标识，用于召回与写入长期记忆（默认 default）
     */
    @GetMapping("/rag/citation")
    public Result<String> chatWithRagCitation(@RequestParam String message,
                                             @RequestParam(defaultValue = "default") String chatId,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(defaultValue = "default") String userId) {
        return Result.success(loveApp.doChatWithRagCitation(message, chatId, status, userId));
    }

    /**
     * 清空指定会话的对话记忆与身份状态记录
     */
    @PostMapping("/memory/clear")
    public Result<String> clearMemory(@RequestParam String chatId) {
        loveApp.clearChatMemory(chatId);
        return Result.success("会话记忆已清空: " + chatId);
    }

    /**
     * 查询某个用户的全部长期记忆（调试接口）
     */
    @GetMapping("/memory/long/list")
    public Result<List<UserLongMemory>> listLongTermMemory(@RequestParam String userId) {
        return Result.success(longTermMemoryService.listByUser(userId));
    }

    /**
     * 测试长期记忆向量召回（调试接口）：返回与问题相关的长期记忆内容
     */
    @GetMapping("/memory/long/retrieve")
    public Result<List<String>> retrieveLongTermMemory(@RequestParam String userId,
                                                       @RequestParam String query,
                                                       @RequestParam(required = false) String identityStatus) {
        return Result.success(longTermMemoryService.retrieve(userId, identityStatus, query));
    }

    /**
     * 手动归档某个用户指定身份的长期记忆（调试接口）
     */
    @PostMapping("/memory/long/archive")
    public Result<Integer> archiveLongTermMemory(@RequestParam String userId,
                                                 @RequestParam String identityStatus) {
        return Result.success(longTermMemoryService.archiveOldIdentity(userId, identityStatus));
    }

    /**
     * RAG 恋爱对象推荐：向量检索匹配候选人，输出推荐结果 + 匹配理由
     */
    @GetMapping("/recommend")
    public Result<String> recommend(@RequestParam String question) {
        return Result.success(loverRecommendService.recommend(question));
    }
}
