package com.huang.aiagent.controller;

import com.huang.aiagent.agent.BaseAgent;
import com.huang.aiagent.agent.Manus;
import com.huang.aiagent.app.LoveApp;
import com.huang.aiagent.conversation.ConversationService;
import jakarta.annotation.Resource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.UUID;

@RestController
@RequestMapping("/ai")
public class AiController {

    @Resource
    private LoveApp loveApp;

    @Resource
    private ToolCallback[] allTools;

    @Resource
    private ChatModel dashscopeChatModel;

    @Resource
    private ConversationService conversationService;

    /**
     * 流式调用 Manus 超级智能体
     *
     * @param message 用户消息
     * @param chatId  会话 ID（可选，不传时服务端生成）
     * @param userId  用户标识（可选，默认 default）
     * @return SseEmitter
     */
    @GetMapping("/manus/chat")
    public SseEmitter doChatWithManus(String message,
                                      @RequestParam(required = false) String chatId,
                                      @RequestParam(required = false, defaultValue = "default") String userId) {
        String conversationId = (chatId == null || chatId.isBlank())
                ? "manus-" + UUID.randomUUID()
                : chatId.trim();
        conversationService.recordUserMessage(conversationId, "manus", userId, message);
        Manus manus = new Manus(allTools, dashscopeChatModel);
        BaseAgent.StreamListener listener = new BaseAgent.StreamListener() {
            @Override
            public void onFinish(String finalAnswer, String fullOutput, boolean success, String error) {
                String content = fullOutput == null ? "" : fullOutput;
                if (content.isEmpty() && !success && error != null) {
                    content = "执行错误: " + error;
                }
                conversationService.recordAssistantMessage(conversationId, content, success ? "done" : "error");
            }
        };
        return manus.runStream(message, listener);
    }


    // 同步对话
    @GetMapping("/love_app/chat/sync")
    public String doChatWithLoveAppSync(String message, String chatId) {

        return loveApp.doChat(message, chatId);

    }

    //    流式对话·
    @GetMapping(value = "/love_app/chat/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> doChatWithLoveAppSSE(String message, String chatId) {
        return loveApp.doChatByStream(message, chatId);
    }

    // 流式对话-Emitter
    @GetMapping("/love_app/chat/sse/emitter")
    public SseEmitter doChatWithLoveAppSseEmitter(String message, String chatId) {
        // 创建一个超时时间较长的 SseEmitter
        SseEmitter emitter = new SseEmitter(180000L); // 3分钟超时
        // 获取 Flux 数据流并直接订阅
        loveApp.doChatByStream(message, chatId)
                .subscribe(
                        // 处理每条消息
                        chunk -> {
                            try {
                                emitter.send(chunk);
                            } catch (IOException e) {
                                emitter.completeWithError(e);
                            }
                        },
                        // 处理错误
                        emitter::completeWithError,
                        // 处理完成
                        emitter::complete
                );
        // 返回emitter
        return emitter;
    }

}
