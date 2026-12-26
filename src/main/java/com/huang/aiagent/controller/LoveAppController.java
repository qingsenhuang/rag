package com.huang.aiagent.controller;

import com.huang.aiagent.app.LoveApp;
import com.huang.aiagent.common.Result;
import com.huang.service.LoverRecommendService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 恋爱应用接口
 */
@RestController
@RequestMapping("/love")
public class LoveAppController {

    @Resource
    private LoveApp loveApp;

    @Resource
    private LoverRecommendService loverRecommendService;

    /**
     * RAG 对话（走 LoveApp 已有的 QuestionAnswerAdvisor 链路，带对话记忆）
     */
    @GetMapping("/rag/chat")
    public Result<String> chatWithRag(@RequestParam String message,
                                      @RequestParam(defaultValue = "default") String chatId) {
        return Result.success(loveApp.doChatWithRag(message, chatId));
    }

    /**
     * RAG 恋爱对象推荐：向量检索匹配候选人，输出推荐结果 + 匹配理由
     */
    @GetMapping("/recommend")
    public Result<String> recommend(@RequestParam String question) {
        return Result.success(loverRecommendService.recommend(question));
    }
}
