package com.huang.aiagent.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.io.IOException;

/**
 * 工具调用异常处理学习示例工具
 *
 * 仅用于学习 ToolExecutionExceptionProcessor 的异常处理策略，
 * 不注册到 ToolRegistration，不影响 LoveApp 现有工具链路。
 */
public class ToolExceptionDemoTool {

    /**
     * 模拟网络 / IO 异常
     */
    @Tool(description = "Demo tool that simulates an IO exception when accessing a resource")
    public String simulateIoException(
            @ToolParam(description = "Resource URL to access") String url) throws IOException {
        throw new IOException("Simulated network error while accessing: " + url);
    }

    /**
     * 模拟安全异常
     */
    @Tool(description = "Demo tool that simulates a security exception")
    public String simulateSecurityException(
            @ToolParam(description = "Operation name") String operation) {
        throw new SecurityException("Simulated security exception for operation: " + operation);
    }

    /**
     * 模拟普通运行时异常
     */
    @Tool(description = "Demo tool that simulates a runtime exception")
    public String simulateRuntimeException(
            @ToolParam(description = "Error message") String message) {
        throw new IllegalStateException("Simulated tool error: " + message);
    }
}
