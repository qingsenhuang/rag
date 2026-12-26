package com.huang.aiagent.llm;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.huang.aiagent.exception.BusinessException;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ChatClient 注册中心（多模型接入层）
 * 统一管理多个模型的 ChatClient，调用方按模型别名获取并调用，无需关心底层 ChatModel 和模型切换细节。
 * 目前已接入 DashScope 系列模型，后续接入其他厂商时可通过 register 方法动态注册。
 */
@Component
@Slf4j
public class ChatClientRegistry {

    /**
     * 模型别名 -> ChatClient
     */
    private final Map<String, ChatClient> chatClients = new ConcurrentHashMap<>();

    /**
     * 模型别名 -> 实际模型名
     */
    private final Map<String, String> modelNames = new ConcurrentHashMap<>();

    private final AiModelProperties properties;

    /**
     * 当前项目默认的 DashScope ChatModel，由 spring-ai-alibaba-starter-dashscope 自动配置
     */
    private final ChatModel dashscopeChatModel;

    public ChatClientRegistry(AiModelProperties properties, ChatModel dashscopeChatModel) {
        this.properties = properties;
        this.dashscopeChatModel = dashscopeChatModel;
    }

    /**
     * 启动时按配置注册 DashScope 模型：每个模型对应一个 ChatClient
     */
    @PostConstruct
    public void init() {
        properties.getModels().forEach((alias, modelName) -> {
            chatClients.put(alias, createDashScopeChatClient(modelName));
            modelNames.put(alias, modelName);
            log.info("注册模型 [{}] -> {}", alias, modelName);
        });
        if (!chatClients.containsKey(properties.getDefaultModel())) {
            log.warn("默认模型 [{}] 未在 app.ai.models 中配置，可用模型: {}", properties.getDefaultModel(), listModels());
        }
    }

    /**
     * 创建一个固定使用指定模型的 ChatClient
     */
    private ChatClient createDashScopeChatClient(String modelName) {
        // 1.0.0 GA 的 DashScopeChatOptions 通过 setModel 指定模型
        DashScopeChatOptions options = new DashScopeChatOptions();
        options.setModel(modelName);
        return ChatClient.builder(dashscopeChatModel)
                .defaultOptions(options)
                .build();
    }

    /**
     * 获取指定模型别名的 ChatClient
     */
    public ChatClient get(String modelKey) {
        ChatClient chatClient = chatClients.get(modelKey);
        if (chatClient == null) {
            throw new BusinessException("未知模型: " + modelKey + "，可用模型: " + listModels());
        }
        return chatClient;
    }

    /**
     * 获取指定模型别名对应的实际模型名
     */
    public String getModelName(String modelKey) {
        String modelName = modelNames.get(modelKey);
        if (modelName == null) {
            throw new BusinessException("未知模型: " + modelKey + "，可用模型: " + listModels());
        }
        return modelName;
    }

    /**
     * 获取默认模型的 ChatClient
     */
    public ChatClient getDefault() {
        return get(properties.getDefaultModel());
    }

    /**
     * 是否存在指定模型的 ChatClient
     */
    public boolean contains(String modelKey) {
        return chatClients.containsKey(modelKey);
    }

    /**
     * 列出已注册的模型别名
     */
    public Set<String> listModels() {
        return Collections.unmodifiableSet(chatClients.keySet());
    }

    /**
     * 动态注册其他厂商/自定义的 ChatClient（如后续接入 OpenAI、DeepSeek 等）
     */
    public void register(String modelKey, ChatClient chatClient) {
        register(modelKey, modelKey, chatClient);
    }

    /**
     * 动态注册其他厂商/自定义的 ChatClient，并记录实际模型名
     */
    public void register(String modelKey, String modelName, ChatClient chatClient) {
        chatClients.put(modelKey, chatClient);
        modelNames.put(modelKey, modelName);
        log.info("动态注册模型 [{}] -> {}", modelKey, modelName);
    }

    /**
     * 使用指定模型发起一次对话
     */
    public String chat(String modelKey, String message) {
        return get(modelKey).prompt()
                .user(message)
                .call()
                .content();
    }

    /**
     * 使用指定模型 + 系统提示词发起一次对话
     */
    public String chat(String modelKey, String systemPrompt, String message) {
        return get(modelKey).prompt()
                .system(systemPrompt)
                .user(message)
                .call()
                .content();
    }

    /**
     * 使用默认模型发起一次对话
     */
    public String chatDefault(String message) {
        return getDefault().prompt()
                .user(message)
                .call()
                .content();
    }
}
