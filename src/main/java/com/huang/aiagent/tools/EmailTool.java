package com.huang.aiagent.tools;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import java.util.regex.Pattern;

/**
 * 邮件发送工具
 *
 * @deprecated 已撤回使用，暂不注册到工具列表与对外接口，仅保留代码备查
 */
@Deprecated
@Slf4j
public class EmailTool {

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");

    private final ObjectProvider<JavaMailSender> mailSenderProvider;

    /**
     * 发件人邮箱，默认取 spring.mail.username
     */
    private final String from;

    public EmailTool(ObjectProvider<JavaMailSender> mailSenderProvider,
                     @Value("${spring.mail.username:}") String from) {
        this.mailSenderProvider = mailSenderProvider;
        this.from = from;
    }

    /**
     * 发送纯文本邮件
     *
     * @param to      收件人邮箱
     * @param subject 邮件主题
     * @param content 邮件正文
     */
    @Tool(description = "Send a plain text email to the specified recipient")
    public String sendEmail(
            @ToolParam(description = "Recipient email address") String to,
            @ToolParam(description = "Email subject") String subject,
            @ToolParam(description = "Email body content") String content) {
        if (to == null || !EMAIL_PATTERN.matcher(to.trim()).matches()) {
            return "邮件发送失败：收件人邮箱格式不正确";
        }
        if (subject == null || subject.isBlank()) {
            return "邮件发送失败：邮件主题不能为空";
        }
        if (content == null || content.isBlank()) {
            return "邮件发送失败：邮件内容不能为空";
        }
        JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
        if (mailSender == null) {
            return "邮件发送失败：邮件服务未配置（请检查 spring.mail.* 配置）";
        }
        if (from == null || from.isBlank()) {
            return "邮件发送失败：未配置发件邮箱（请设置环境变量 MAIL_USERNAME / MAIL_PASSWORD）";
        }
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(from);
            message.setTo(to.trim());
            message.setSubject(subject);
            message.setText(content);
            mailSender.send(message);
            log.info("[EmailTool] 邮件发送成功, to={}, subject={}", to.trim(), subject);
            return "邮件发送成功，收件人：" + to.trim() + "，主题：" + subject;
        } catch (MailException e) {
            log.error("[EmailTool] 邮件发送失败, to={}, subject={}", to.trim(), subject, e);
            return "邮件发送失败：" + e.getMessage();
        }
    }
}
