package com.huang.aiagent.advisor;

/* ===================== 原有 M6 版本实现（已注释保留） =====================
import com.huang.aiagent.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.advisor.api.AdvisedRequest;
import org.springframework.ai.chat.client.advisor.api.AdvisedResponse;
import org.springframework.ai.chat.client.advisor.api.CallAroundAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAroundAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAroundAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAroundAdvisorChain;
import reactor.core.publisher.Flux;

import java.util.Collection;
import java.util.List;

@Slf4j
public class BannedWordAdvisor implements CallAroundAdvisor, StreamAroundAdvisor {

    private static final List<String> DEFAULT_BANNED_WORDS = List.of("暴力", "色情", "赌博", "诈骗");

    private final Collection<String> bannedWords;

    public BannedWordAdvisor() {
        this(DEFAULT_BANNED_WORDS);
    }

    public BannedWordAdvisor(Collection<String> bannedWords) {
        this.bannedWords = bannedWords;
    }

    private AdvisedRequest before(AdvisedRequest request) {
        String userText = request.userText();
        if (userText != null) {
            for (String word : bannedWords) {
                if (userText.contains(word)) {
                    log.warn("用户输入命中违禁词: {}", word);
                    throw new BusinessException("输入包含违禁词【" + word + "】，请修改后再试");
                }
            }
        }
        return request;
    }

    @Override
    public AdvisedResponse aroundCall(AdvisedRequest advisedRequest, CallAroundAdvisorChain chain) {
        return chain.nextAroundCall(this.before(advisedRequest));
    }

    @Override
    public Flux<AdvisedResponse> aroundStream(AdvisedRequest advisedRequest, StreamAroundAdvisorChain chain) {
        return chain.nextAroundStream(this.before(advisedRequest));
    }

    @Override
    public String getName() {
        return this.getClass().getSimpleName();
    }

    @Override
    public int getOrder() {
        // 数值越小优先级越高，保证违禁词校验最先执行
        return -100;
    }
}
======================== 原有 M6 版本实现结束 ======================== */

import com.huang.aiagent.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.UserMessage;
import reactor.core.publisher.Flux;

import java.util.Collection;
import java.util.List;

/**
 * 违禁词校验 Advisor（适配 Spring AI 1.0.0 GA）
 * 在请求到达大模型之前拦截包含违禁词的用户输入，命中即抛出业务异常
 */
@Slf4j
public class BannedWordAdvisor implements CallAdvisor, StreamAdvisor {

    private static final List<String> DEFAULT_BANNED_WORDS = List.of("暴力", "色情", "赌博", "诈骗");

    private final Collection<String> bannedWords;

    public BannedWordAdvisor() {
        this(DEFAULT_BANNED_WORDS);
    }

    public BannedWordAdvisor(Collection<String> bannedWords) {
        this.bannedWords = bannedWords;
    }

    private ChatClientRequest before(ChatClientRequest request) {
        String userText = request.prompt().getUserMessages().stream()
                .findFirst()
                .map(UserMessage::getText)
                .orElse(null);
        if (userText != null) {
            for (String word : bannedWords) {
                if (userText.contains(word)) {
                    log.warn("用户输入命中违禁词: {}", word);
                    throw new BusinessException("输入包含违禁词【" + word + "】，请修改后再试");
                }
            }
        }
        return request;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest chatClientRequest, CallAdvisorChain callAdvisorChain) {
        return callAdvisorChain.nextCall(this.before(chatClientRequest));
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest chatClientRequest,
                                                 StreamAdvisorChain streamAdvisorChain) {
        return streamAdvisorChain.nextStream(this.before(chatClientRequest));
    }

    @Override
    public String getName() {
        return this.getClass().getSimpleName();
    }

    @Override
    public int getOrder() {
        // 数值越小优先级越高，保证违禁词校验最先执行
        return -100;
    }
}
