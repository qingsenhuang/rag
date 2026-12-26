package com.huang.aiagent.demo;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/demo")
public class TestApiKey {

    @Value("${AI_DASHSCOPE_API_KEY:NOT_FOUND}")
    private String dashKey;

    @GetMapping("/checkKey")
    public String checkKey() {
        if ("NOT_FOUND".equals(dashKey)) {
            return "❌ 没有读到 AI_DASHSCOPE_API_KEY";
        }
        // 只返回前缀，防止密钥泄露
        return "✅ 读取成功，key 开头：" + dashKey.substring(0, 10);
    }
}
