package com.huang.aiagent.agent;

import cn.hutool.core.util.StrUtil;
import com.huang.aiagent.agent.model.AgentState;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 抽象基础代理类，用于管理代理状态和执行流程。  
 *   
 * 提供状态转换、内存管理和基于步骤的执行循环的基础功能。  
 * 子类必须实现step方法。  
 */  
@Data
@Slf4j
public abstract class BaseAgent {
  
    // 核心属性  
    private String name;  
  
    // 提示  
    private String systemPrompt;  
    private String nextStepPrompt;  
  
    // 状态  
    private AgentState state = AgentState.IDLE;
  
    // 执行控制  
    private int maxSteps = 10;  
    private int currentStep = 0;  
  
    // LLM  
    private ChatClient chatClient;
  
    // Memory（需要自主维护会话上下文）  
    private List<Message> messageList = new ArrayList<>();

    // 无工具调用时模型返回的最终回答
    private String lastAnswer;

    /**
     * 流式输出监听器：用于外部监听事件与结束（如历史会话持久化）
     */
    public interface StreamListener {
        default void onEvent(String event) {
        }

        default void onFinish(String finalAnswer, String fullOutput, boolean success, String error) {
        }
    }
  
    /**  
     * 运行代理  
     *  
     * @param userPrompt 用户提示词  
     * @return 执行结果  
     */  
    public String run(String userPrompt) {  
        if (this.state == AgentState.RUNNING) {  
            throw new RuntimeException("Cannot run agent from state: " + this.state);  
        }  
        if (StrUtil.isBlank(userPrompt)) {
            throw new RuntimeException("Cannot run agent with empty user prompt");  
        }  
        // 允许同一个 Agent 实例复用：上一轮已结束或出错时重置状态与上下文
        if (this.state == AgentState.FINISHED || this.state == AgentState.ERROR) {
            this.state = AgentState.IDLE;
            this.currentStep = 0;
            this.messageList.clear();
        }
        // 更改状态  
        state = AgentState.RUNNING;  
        // 记录消息上下文  
        messageList.add(new UserMessage(userPrompt));
        // 保存结果列表  
        List<String> results = new ArrayList<>();
        try {  
            for (int i = 0; i < maxSteps && state == AgentState.RUNNING; i++) {  
                int stepNumber = i + 1;  
                currentStep = stepNumber;  
                log.info("Executing step " + stepNumber + "/" + maxSteps);  
                // 单步执行  
                String stepResult = step();  
                String result = "Step " + stepNumber + ": " + stepResult;  
                results.add(result);  
            }  
            // 检查是否超出步骤限制（仅在仍在运行时补充终止说明）
            if (state == AgentState.RUNNING && currentStep >= maxSteps) {  
                state = AgentState.FINISHED;  
                results.add("Terminated: Reached max steps (" + maxSteps + ")");  
            }  
            return String.join("\n", results);  
        } catch (Exception e) {  
            state = AgentState.ERROR;  
            log.error("Error executing agent", e);  
            return "执行错误" + e.getMessage();  
        } finally {  
            // 清理资源  
            this.cleanup();  
        }  
    }  
  
    /**  
     * 执行单个步骤  
     *  
     * @return 步骤执行结果  
     */  
    public abstract String step();  
  
    /**  
     * 清理资源  ,暂时不用
     */  
    protected void cleanup() {  
        // 子类可以重写此方法来清理资源  
    }


    /**
     * 运行代理（流式输出）
     *
     * @param userPrompt 用户提示词
     * @return SseEmitter实例
     */
    public SseEmitter runStream(String userPrompt) {
        return runStream(userPrompt, null);
    }

    public SseEmitter runStream(String userPrompt, StreamListener listener) {
        // 创建SseEmitter，设置较长的超时时间
        SseEmitter emitter = new SseEmitter(300000L); // 5分钟超时
        StringBuilder output = new StringBuilder();

        // 使用线程异步处理，避免阻塞主线程
        CompletableFuture.runAsync(() -> {
            try {
                if (this.state != AgentState.IDLE) {
                    String err = "错误：无法从状态运行代理: " + this.state;
                    sendEvent(emitter, output, listener, err);
                    notifyFinish(listener, lastAnswer, output.toString(), false, err);
                    emitter.complete();
                    return;
                }
                if (StrUtil.isBlank(userPrompt)) {
                    String err = "错误：不能使用空提示词运行代理";
                    sendEvent(emitter, output, listener, err);
                    notifyFinish(listener, lastAnswer, output.toString(), false, err);
                    emitter.complete();
                    return;
                }

                // 更改状态
                state = AgentState.RUNNING;
                lastAnswer = null;
                // 记录消息上下文
                messageList.add(new UserMessage(userPrompt));

                try {
                    for (int i = 0; i < maxSteps && state != AgentState.FINISHED; i++) {
                        int stepNumber = i + 1;
                        currentStep = stepNumber;
                        log.info("Executing step " + stepNumber + "/" + maxSteps);

                        // 单步执行
                        String stepResult = step();
                        String result = "Step " + stepNumber + ": " + stepResult;

                        // 发送每一步的结果
                        sendEvent(emitter, output, listener, result);
                    }
                    // 无工具调用时模型给出的最终回答单独发送，避免只输出“思考完成 - 无需行动”
                    if (state == AgentState.FINISHED && StrUtil.isNotBlank(lastAnswer)) {
                        sendEvent(emitter, output, listener, lastAnswer);
                    }
                    // 检查是否超出步骤限制
                    if (currentStep >= maxSteps && state != AgentState.FINISHED) {
                        state = AgentState.FINISHED;
                        sendEvent(emitter, output, listener, "执行结束: 达到最大步骤 (" + maxSteps + ")");
                    }
                    // 先回调持久化，再结束 SSE，避免前端流结束后立即刷新列表查不到记录
                    notifyFinish(listener, lastAnswer, output.toString(), true, null);
                    // 正常完成
                    emitter.complete();
                } catch (Exception e) {
                    state = AgentState.ERROR;
                    log.error("执行智能体失败", e);
                    try {
                        sendEvent(emitter, output, listener, "执行错误: " + e.getMessage());
                        notifyFinish(listener, lastAnswer, output.toString(), false, e.getMessage());
                        emitter.complete();
                    } catch (Exception ex) {
                        notifyFinish(listener, lastAnswer, output.toString(), false, e.getMessage());
                        emitter.completeWithError(ex);
                    }
                } finally {
                    // 清理资源
                    this.cleanup();
                }
            } catch (Exception e) {
                emitter.completeWithError(e);
                notifyFinish(listener, lastAnswer, output.toString(), false, e.getMessage());
            }
        });

        // 设置超时和完成回调
        emitter.onTimeout(() -> {
            this.state = AgentState.ERROR;
            this.cleanup();
            log.warn("SSE connection timed out");
        });

        emitter.onCompletion(() -> {
            if (this.state == AgentState.RUNNING) {
                this.state = AgentState.FINISHED;
            }
            this.cleanup();
            log.info("SSE connection completed");
        });

        return emitter;
    }

    private void sendEvent(SseEmitter emitter, StringBuilder output, StreamListener listener, String event) throws IOException {
        if (event == null) {
            return;
        }
        if (output.length() > 0) {
            output.append("\n\n");
        }
        output.append(event);
        emitter.send(event);
        if (listener != null) {
            listener.onEvent(event);
        }
    }

    private void notifyFinish(StreamListener listener, String finalAnswer, String fullOutput,
                              boolean success, String error) {
        if (listener == null) {
            return;
        }
        try {
            listener.onFinish(finalAnswer, fullOutput, success, error);
        } catch (Exception e) {
            log.error("智能体流结束回调执行失败", e);
        }
    }



}
