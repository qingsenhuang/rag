package com.huang.aiagent.app;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;

/**
 * 多模态图片理解助手
 * 基于通义千问 qwen-vl 系列模型，让 AI 解释图片内容
 */
@Component
@Slf4j
public class VisionApp {

    private static final String VISION_MODEL = "qwen-vl-plus";

    private final ChatClient chatClient;

    public VisionApp(ChatModel dashscopeChatModel) {
        this.chatClient = ChatClient.builder(dashscopeChatModel).build();
    }

    /**
     * 让 AI 解释图片内容
     *
     * @param question      针对图片的问题
     * @param mimeType      图片类型，如 MimeTypeUtils.IMAGE_JPEG
     * @param imageResource 图片资源，支持 classpath:、file:、https: 等形式
     * @return AI 对图片的描述
     */
    public String analyzeImage(String question, MimeType mimeType, Resource imageResource) {
        // 原 M6 写法（已注释保留）：
        // DashScopeChatOptions options = DashScopeChatOptions.builder().withModel(VISION_MODEL).build();
        // 1.0.0 GA 的 DashScopeChatOptions 不再提供 builder().withModel()，改为无参构造 + setModel
        DashScopeChatOptions options = new DashScopeChatOptions();
        options.setModel(VISION_MODEL);
        String content = chatClient.prompt()
                // 多模态需切换到 qwen-vl 系列模型，不影响默认的 qwen-plus 配置
                .options(options)
                .user(userSpec -> userSpec.text(question).media(mimeType, imageResource))
                .call()
                .content();
        log.info("vision content: {}", content);
        return content;
    }

    /**
     * 默认按 PNG 图片解析，并使用通用提问
     */
    public String analyzeImage(Resource imageResource) {
        return analyzeImage("请详细描述这张图片的内容", MimeTypeUtils.IMAGE_PNG, imageResource);
    }
}
