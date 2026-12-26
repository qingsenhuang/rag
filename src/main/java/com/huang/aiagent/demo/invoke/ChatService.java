package com.huang.aiagent.demo.invoke;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * Spring AI ChatClient 多种调用方式示例
 */
// 方式1：使用构造器注入
@Service
@Slf4j
@RequiredArgsConstructor
public class ChatService {

    private final ChatClient.Builder chatClientBuilder;

    private ChatClient chatClient;

    @PostConstruct
    public void init() {
        this.chatClient = chatClientBuilder
                .defaultSystem("你是恋爱顾问")
                .build();
    }

    // ========== 以下为 4 种调用方式示例（均改为方法调用，避免 Bean 初始化时触发真实 AI 请求） ==========

    /** 1. 返回 ChatResponse 对象（包含元数据如 token 使用量） */
    public ChatResponse chatResponse() {
        return chatClient.prompt()
                .user("Tell me a joke")
                .call()
                .chatResponse();
    }

    /** 2.1 返回单个实体对象（自动映射） */
    public record ActorFilms(String actor, List<String> movies) {}

    public ActorFilms actorFilms() {
        return chatClient.prompt()
                .user("Generate the filmography for a random actor.")
                .call()
                .entity(ActorFilms.class);
    }

    /** 2.2 返回泛型集合 */
    public List<ActorFilms> multipleActors() {
        return chatClient.prompt()
                .user("Generate filmography for Tom Hanks and Bill Murray.")
                .call()
                .entity(new ParameterizedTypeReference<List<ActorFilms>>() {});
    }

    /** 3. 流式返回（打字机效果） */
    public Flux<String> streamContent() {
        return chatClient.prompt()
                .user("Tell me a story")
                .stream()
                .content();
    }

    /** 3. 流式返回 ChatResponse（带元数据） */
    public Flux<ChatResponse> streamChatResponse() {
        return chatClient.prompt()
                .user("Tell me a story")
                .stream()
                .chatResponse();
    }
}

//// 方式2：使用建造者模式
//ChatClient chatClient = ChatClient.builder(chatModel)
//    .defaultSystem("你是恋爱顾问")
//    .build();
