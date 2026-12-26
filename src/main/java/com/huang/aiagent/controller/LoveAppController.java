package com.huang.aiagent.controller;

import com.huang.aiagent.app.LoveApp;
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
     */
    @GetMapping("/chat")
    public Result<String> chat(@RequestParam String message,
                               @RequestParam(defaultValue = "default") String chatId) {
        return Result.success(loveApp.doChat(message, chatId));
    }

    /**
     * RAG 对话（走 LoveApp 已有的 QuestionAnswerAdvisor 链路，带对话记忆）
     */
    @GetMapping("/rag/chat")
    public Result<String> chatWithRag(@RequestParam String message,
                                      @RequestParam(defaultValue = "default") String chatId) {
        return Result.success(loveApp.doChatWithRag(message, chatId));
    }

    /**
     * RAG 对话（带引用标注机制，回答中用 [1][2] 标明检索来源，可与 /rag/chat 并存）
     */
    @GetMapping("/rag/citation")
    public Result<String> chatWithRagCitation(@RequestParam String message,
                                             @RequestParam(defaultValue = "default") String chatId) {
        return Result.success(loveApp.doChatWithRagCitation(message, chatId));
    }

    /**
     * RAG 恋爱对象推荐：向量检索匹配候选人，输出推荐结果 + 匹配理由
     */
    @GetMapping("/recommend")
    public Result<String> recommend(@RequestParam String question) {
        return Result.success(loverRecommendService.recommend(question));
    }
}
