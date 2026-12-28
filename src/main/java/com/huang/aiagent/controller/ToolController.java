package com.huang.aiagent.controller;

import com.huang.aiagent.app.LoveApp;
import com.huang.aiagent.common.Result;
// 邮件工具已废弃，暂不对外暴露邮件接口
// import com.huang.aiagent.tools.EmailTool;
import com.huang.aiagent.tools.TimeTool;
import jakarta.annotation.Resource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.web.bind.annotation.GetMapping;
// import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具调用测试接口（复用 LoveApp 的工具调用链路，不修改 LoveApp）
 */
@RestController
@RequestMapping("/tools")
public class ToolController {

    @Resource
    private LoveApp loveApp;

    @Resource
    private ToolCallback[] allTools;

    @Resource
    private TimeTool timeTool;

    // 邮件工具已废弃，暂不注入
    // @Resource
    // private EmailTool emailTool;

    /**
     * 查看当前已注册的所有工具
     */
    @GetMapping("/list")
    public Result<List<Map<String, String>>> listTools() {
        List<Map<String, String>> tools = new ArrayList<>();
        for (ToolCallback toolCallback : allTools) {
            Map<String, String> tool = new LinkedHashMap<>();
            tool.put("name", toolCallback.getToolDefinition().name());
            tool.put("description", toolCallback.getToolDefinition().description());
            tools.add(tool);
        }
        return Result.success(tools);
    }

    /**
     * 通过大模型进行工具调用对话（支持时间、邮件、文件、搜索、PDF 等工具）
     */
    @GetMapping("/chat")
    public Result<String> chatWithTools(@RequestParam String message,
                                        @RequestParam(defaultValue = "default") String chatId,
                                        @RequestParam(defaultValue = "default") String userId) {
        return Result.success(loveApp.doChatWithTools(message, chatId, userId));
    }

    /**
     * 直接测试时间工具（不经过大模型）
     */
    @GetMapping("/time")
    public Result<String> currentTime(@RequestParam(required = false) String timeZone) {
        return Result.success(timeTool.getCurrentDateTime(timeZone));
    }

    /**
     * 直接测试邮件发送工具（不经过大模型）
     * 邮件工具已废弃，暂不对外暴露
     */
    // @PostMapping("/email")
    // public Result<String> sendEmail(@RequestParam String to,
    //                                 @RequestParam String subject,
    //                                 @RequestParam String content) {
    //     return Result.success(emailTool.sendEmail(to, subject, content));
    // }
}
