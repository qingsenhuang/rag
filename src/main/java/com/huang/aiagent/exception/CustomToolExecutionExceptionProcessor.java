package com.huang.aiagent.exception;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;

import java.io.IOException;

/**
 * 自定义工具执行异常处理器（学习示例）
 *
 * 处理策略参考 Spring AI 官方示例：
 * 1. IO / 网络异常：返回友好提示给大模型，让模型换一种方式尝试
 * 2. 安全异常：直接抛出，由上层调用方处理
 * 3. 其他异常：返回包含详细错误信息的字符串给大模型
 *
 * 暂不注册到 Spring 容器，避免影响现有工具调用链路；
 * 后续需要启用时取消下方 @Component 注释即可。
 */
// @Component
@Slf4j
public class CustomToolExecutionExceptionProcessor implements ToolExecutionExceptionProcessor {

    @Override
    public String process(ToolExecutionException exception) {
        Throwable cause = exception.getCause();
        String toolName = exception.getToolDefinition() != null
                ? exception.getToolDefinition().name()
                : "unknown";
        log.warn("[ToolException] 工具执行异常, tool={}, cause={}",
                toolName, cause == null ? exception.getMessage() : cause.toString());

        if (cause instanceof IOException) {
            // 网络错误返回友好消息给模型，避免模型拿到生硬的技术异常
            return "Unable to access external resource. Please try a different approach.";
        }
        if (cause instanceof SecurityException) {
            // 安全异常直接抛出，由上层调用方处理
            throw exception;
        }
        // 其他异常返回详细信息
        return "Error executing tool: " + exception.getMessage();
    }
}
