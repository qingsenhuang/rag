package com.huang.aiagent.llm;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 多模型接入配置
 * 对应 application.yml 中的 app.ai.*
 */
@Data
@Component
@ConfigurationProperties(prefix = "app.ai")
public class AiModelProperties {

    /**
     * 默认使用的模型别名（对应 models 的 key）
     */
    private String defaultModel = "qwen-plus";

    /**
     * 模型别名 -> 实际模型名（目前为 DashScope 模型名，如 qwen-plus、qwen-max）
     */
    private Map<String, String> models = new LinkedHashMap<>();
}
