package com.huang.aiagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

// 扫描根放宽到 com.huang，才能注册 com.huang.service 等其他包下的 Bean
@SpringBootApplication(scanBasePackages = "com.huang")
public class AiAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(AiAgentApplication.class, args);
    }

}
