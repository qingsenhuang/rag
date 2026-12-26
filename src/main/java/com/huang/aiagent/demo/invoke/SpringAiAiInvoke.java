package com.huang.aiagent.demo.invoke;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.stereotype.Component;

/**
 * Spring AI ChatModel vs ChatClient 对比示例
 * 注：示例方法均改为手动调用，避免 Spring 容器启动时触发真实 AI 请求
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class SpringAiAiInvoke {

    private final ChatModel chatModel;           // 自动配置好的 ChatModel（推荐：按类型注入，Bean 名无关）
    private final ChatClient.Builder chatClientBuilder;

    private ChatClient chatClient;

    @PostConstruct
    public void init() {
        this.chatClient = chatClientBuilder
                .defaultSystem("你是恋爱顾问")
                .build();
    }

    /** 基础用法：直接 ChatModel 调用 */
    public String basicModelCall(String message) {
        return chatModel.call(message);
    }

    /** 高级用法：ChatClient 调用 */
    public String chatClientCall(String message) {
        return chatClient.prompt().user(message).call().content();
    }
}
