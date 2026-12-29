package com.huang.aiagent.chatmemory.shortterm;

import cn.hutool.core.io.FileUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话身份状态管理器：记录每个会话当前的身份（单身/恋爱/已婚）并持久化，
 * 用于识别身份切换并路由到对应的短期记忆分桶，避免上下文串扰，同时重启后可恢复。
 */
@Component
@Slf4j
public class ChatStatusManager {

    public static final String STATUS_SINGLE = "单身";
    public static final String STATUS_LOVING = "恋爱";
    public static final String STATUS_MARRIED = "已婚";

    // chatId -> 当前身份状态；启动时从文件加载、变更时落盘，避免应用重启后身份记录丢失
    private final Map<String, String> chatStatusMap = new ConcurrentHashMap<>();

    // 身份状态持久化文件：与短期记忆文件同目录，保证重启后仍能兜底身份并识别切换
    private static final String DEFAULT_STATUS_FILE_PATH = System.getProperty("user.dir") + "/tmp/chat-memory/chat-status.json";
    private final String statusFilePath;

    public ChatStatusManager() {
        this(DEFAULT_STATUS_FILE_PATH);
    }

    /**
     * 供单元测试指定独立的状态文件路径，避免测试写入真实的运行数据文件
     */
    ChatStatusManager(String statusFilePath) {
        this.statusFilePath = statusFilePath;
    }

    /**
     * 应用启动后加载已持久化的会话身份状态；文件不存在或损坏时按空状态处理
     */
    @PostConstruct
    public void loadFromFile() {
        File file = new File(statusFilePath);
        if (!file.exists()) {
            log.info("会话身份状态文件不存在，按空状态启动: {}", statusFilePath);
            return;
        }
        try {
            JSONObject json = JSONUtil.parseObj(FileUtil.readUtf8String(file));
            for (String chatId : json.keySet()) {
                String status = json.getStr(chatId);
                if (status != null && !status.isBlank()) {
                    chatStatusMap.put(chatId, status);
                }
            }
            log.info("加载会话身份状态 {} 条: {}", chatStatusMap.size(), statusFilePath);
        } catch (Exception e) {
            log.error("加载会话身份状态失败，按空状态处理: {}", e.getMessage(), e);
        }
    }

    /**
     * 将会话身份状态写入文件（同步方法，避免并发写入导致文件内容错乱）
     */
    private synchronized void saveToFile() {
        try {
            File file = new File(statusFilePath);
            FileUtil.mkParentDirs(file);
            FileUtil.writeUtf8String(JSONUtil.toJsonStr(chatStatusMap), file);
        } catch (Exception e) {
            log.error("保存会话身份状态失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 解析本次请求的身份状态：优先使用接口传入的 status，未传时按提问关键词推断
     *
     * @param status  接口传入的可选身份（单身/恋爱/已婚，也兼容 single/love/married）
     * @param message 用户本次提问，用于未传 status 时做关键词推断
     * @return 归一化后的身份状态；无法识别时返回 null
     */
    public String resolveStatus(String status, String message) {
        String normalized = normalizeStatus(status);
        if (normalized != null) {
            log.info("身份状态解析：使用接口传入 status=[{}] -> [{}]", status, normalized);
            return normalized;
        }
        if (status != null && !status.isBlank()) {
            log.info("身份状态解析：接口传入 status=[{}] 无法识别，降级按提问关键词推断", status);
        }
        String inferred = inferStatusFromMessage(message);
        if (inferred == null) {
            log.info("身份状态解析：接口未传/无法识别 status，且提问关键词未命中任何身份，返回 null 交由调用方兜底");
        } else {
            log.info("身份状态解析：接口未传 status，按提问关键词推断 -> [{}]", inferred);
        }
        return inferred;
    }

    /**
     * 判断会话身份是否发生变化，并记录本次身份
     *
     * @param chatId 会话 ID
     * @param status 归一化后的身份状态
     * @return true 表示发生了身份切换（调用方据此切换短期记忆分桶，不再清空历史）；
     *         首次识别身份属于初始化，只记录身份并返回 false
     */
    public boolean checkStatusChanged(String chatId, String status) {
        if (chatId == null || chatId.isBlank() || status == null || status.isBlank()) {
            return false;
        }
        String previous = chatStatusMap.put(chatId, status);
        // 身份发生变化时落盘，保证应用重启后仍能恢复该会话当前身份
        if (previous == null || !previous.equals(status)) {
            saveToFile();
        }
        // 区分初始化与切换：历史身份为空表示首次识别，只记录；历史身份存在且不一致才算切换
        boolean changed = previous != null && !previous.equals(status);
        log.info("会话 [{}] 身份状态对比：历史=[{}]，本次=[{}]，是否发生切换={}（历史为空视为初始化）",
                chatId, previous, status, changed);
        return changed;
    }

    /**
     * 获取会话当前记录的身份状态（用于本次无法识别身份时的兜底）
     */
    public String getStatus(String chatId) {
        return chatId == null ? null : chatStatusMap.get(chatId);
    }

    /**
     * 清空某个会话的身份状态记录（清空对话记忆时同步调用）
     */
    public void remove(String chatId) {
        if (chatId != null) {
            String removed = chatStatusMap.remove(chatId);
            if (removed != null) {
                saveToFile();
            }
            log.info("会话 [{}] 移除身份状态记录，原状态=[{}]", chatId, removed);
        }
    }

    /**
     * 归一化接口传入的身份参数，兼容中文和英文写法
     */
    private String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String s = status.trim();
        if (s.contains("单身") || s.equalsIgnoreCase("single")) {
            return STATUS_SINGLE;
        }
        if (s.contains("已婚") || s.contains("结婚") || s.equalsIgnoreCase("married")) {
            return STATUS_MARRIED;
        }
        if (s.contains("恋爱") || s.equalsIgnoreCase("love") || s.equalsIgnoreCase("loving")) {
            return STATUS_LOVING;
        }
        return null;
    }

    /**
     * 按关键词从提问中推断身份：已婚优先于单身，单身优先于恋爱，
     * 避免“恋爱对象”等词把已婚/单身用户误判为恋爱状态
     */
    private String inferStatusFromMessage(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        if (message.contains("已婚") || message.contains("结婚") || message.contains("婚后")
                || message.contains("老公") || message.contains("老婆")
                || message.contains("婚姻") || message.contains("配偶")) {
            return STATUS_MARRIED;
        }
        if (message.contains("单身") || message.contains("相亲") || message.contains("脱单")) {
            return STATUS_SINGLE;
        }
        if (message.contains("恋爱") || message.contains("对象")
                || message.contains("男朋友") || message.contains("女朋友")
                || message.contains("恋人") || message.contains("另一半")
                || message.contains("情侣")) {
            return STATUS_LOVING;
        }
        return null;
    }
}
