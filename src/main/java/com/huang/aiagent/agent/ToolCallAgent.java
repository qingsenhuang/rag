package com.huang.aiagent.agent;

import cn.hutool.core.collection.CollUtil;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.huang.aiagent.agent.model.AgentState;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 处理工具调用的基础代理类，具体实现了 think 和 act 方法，可以用作创建实例的父类
 */
@EqualsAndHashCode(callSuper = true)// 继承自 ReActAgent，需要比较父类的属性
@Data
@Slf4j
public class ToolCallAgent extends ReActAgent {

    // 终止工具名称，模型调用该工具后结束任务
    private static final String TERMINATE_TOOL_NAME = "terminate";

    // 可用的工具
    private final ToolCallback[] availableTools;

    // 保存了工具调用信息的响应
    private ChatResponse toolCallChatResponse;

    // 工具调用管理者
    private final ToolCallingManager toolCallingManager;

    // 禁用内置的工具调用机制，自己维护上下文
    private final ChatOptions chatOptions;

    public ToolCallAgent(ToolCallback[] availableTools) {
        super();
        this.availableTools = availableTools;
        this.toolCallingManager = ToolCallingManager.builder().build();
        // 适配 Spring AI 1.0.0 GA + Spring AI Alibaba 1.0.0.2：
        // 工具列表放入 ChatOptions，并关闭 internalToolExecutionEnabled，禁用框架自动执行工具，
        // 改由 act() 中调用 ToolCallingManager 手动执行
        List<ToolCallback> toolCallbacks = availableTools == null ? List.of() : List.of(availableTools);
        this.chatOptions = DashScopeChatOptions.builder()
                .withToolCallbacks(toolCallbacks)
                .withInternalToolExecutionEnabled(false)
                .build();
    }

    /**
     * 处理当前状态并决定下一步行动
     *
     * @return 是否需要执行行动
     */
    @Override
    public boolean think() {
        if (getNextStepPrompt() != null && !getNextStepPrompt().isEmpty()) {
            UserMessage userMessage = new UserMessage(getNextStepPrompt());
            getMessageList().add(userMessage);
        }
        List<Message> messageList = getMessageList();
        Prompt prompt = new Prompt(messageList, chatOptions);
        try {
            // 工具列表已通过 chatOptions 传入，这里不再调用 .tools(...)，
            // 避免重复注册工具或触发 Spring AI 内置自动执行
            ChatResponse chatResponse = getChatClient().prompt(prompt)
                    .system(getSystemPrompt())
                    .call()
                    .chatResponse();
            if (chatResponse == null || chatResponse.getResult() == null) {
                log.error(getName() + "的思考过程未返回有效响应");
                setState(AgentState.ERROR);
                return false;
            }
            // 记录响应，用于 Act
            this.toolCallChatResponse = chatResponse;
            AssistantMessage assistantMessage = chatResponse.getResult().getOutput();
            // 输出提示信息
            String result = assistantMessage.getText();
            List<AssistantMessage.ToolCall> toolCallList = assistantMessage.getToolCalls() == null
                    ? List.of()
                    : assistantMessage.getToolCalls();
            log.info(getName() + "的思考: " + result);
            log.info(getName() + "选择了 " + toolCallList.size() + " 个工具来使用");
            String toolCallInfo = toolCallList.stream()
                    .map(toolCall -> String.format("工具名称：%s，参数：%s",
                            toolCall.name(),
                            toolCall.arguments())
                    )
                    .collect(Collectors.joining("\n"));
            log.info(toolCallInfo);
            if (toolCallList.isEmpty()) {
                // 只有不调用工具时，才记录助手消息；模型已给出最终回答，结束本轮任务
                getMessageList().add(assistantMessage);
                // 记录最终回答，供流式输出与历史持久化使用
                setLastAnswer(result);
                setState(AgentState.FINISHED);
                return false;
            } else {
                // 模型直接调用 terminate 结束任务时，若同时给出了最终回答文本，也保留下来用于流式输出
                boolean terminateRequested = toolCallList.stream()
                        .anyMatch(toolCall -> TERMINATE_TOOL_NAME.equals(toolCall.name()));
                if (terminateRequested && result != null && !result.isBlank()) {
                    setLastAnswer(result);
                }
                // 需要调用工具时，无需记录助手消息，因为调用工具时会自动记录
                return true;
            }
        } catch (Exception e) {
            log.error(getName() + "的思考过程遇到了问题: " + e.getMessage(), e);
            // 记录错误信息
            getMessageList().add(
                    new AssistantMessage("处理时遇到错误: " + e.getMessage()));
            setState(AgentState.ERROR);
            return false;
        }
    }

    /**
     * 执行工具调用并处理结果
     *
     * @return 执行结果
     */
    @Override
    public String act() {
        if (toolCallChatResponse == null || !toolCallChatResponse.hasToolCalls()) {
            return "没有工具调用";
        }
        List<AssistantMessage.ToolCall> toolCalls = toolCallChatResponse.getResult().getOutput().getToolCalls();
        boolean terminateRequested = toolCalls != null && toolCalls.stream()
                .anyMatch(toolCall -> TERMINATE_TOOL_NAME.equals(toolCall.name()));
        // 手动调用工具（chatOptions 已关闭 internalToolExecutionEnabled，不会自动执行）
        Prompt prompt = new Prompt(getMessageList(), chatOptions);
        ToolExecutionResult toolExecutionResult = toolCallingManager.executeToolCalls(prompt, toolCallChatResponse);
        // 记录消息上下文，conversationHistory 已经包含了助手消息和工具调用返回的结果
        // 包装为可变列表，后续 think() 还需要继续追加 nextStepPrompt
        setMessageList(new ArrayList<>(toolExecutionResult.conversationHistory()));
        // 当前工具调用的结果
        Message lastMessage = CollUtil.getLast(toolExecutionResult.conversationHistory());
        String results;
        if (lastMessage instanceof ToolResponseMessage toolResponseMessage) {
            results = toolResponseMessage.getResponses().stream()
                    .map(response -> "工具 " + response.name() + " 完成了它的任务！结果: " + response.responseData())
                    .collect(Collectors.joining("\n"));
        } else {
            results = "工具调用完成";
        }
        log.info(results);
        if (terminateRequested) {
            // 模型调用 terminate 工具后结束任务
            setState(AgentState.FINISHED);
        }
        return results;
    }
}
