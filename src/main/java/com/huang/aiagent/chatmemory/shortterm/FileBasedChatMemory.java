package com.huang.aiagent.chatmemory.shortterm;

import com.esotericsoftware.kryo.Kryo;
import lombok.extern.slf4j.Slf4j;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import org.objenesis.strategy.StdInstantiatorStrategy;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 基于文件持久化的对话记忆（短期记忆：按会话保存最近若干条消息，超出窗口后只读取最近 MAX_MESSAGES 条）
 */
@Slf4j
public class FileBasedChatMemory implements ChatMemory {


    private final String BASE_DIR;
    // 记忆窗口大小：只保留最近 20 条消息（约 10 轮对话），避免历史无限增长、旧人设长期残留
    private static final int MAX_MESSAGES = 20;
    private static final Kryo kryo = new Kryo();

    // 初始化Kryo，设置不强制注册
    static {
        kryo.setRegistrationRequired(false);
        // 设置实例化策略
        kryo.setInstantiatorStrategy(new StdInstantiatorStrategy());
    }

    // 构造对象时，指定文件保存目录
    public FileBasedChatMemory(String dir) {
        this.BASE_DIR = dir;
        File baseDir = new File(dir);
        if (!baseDir.exists()) {
            baseDir.mkdirs();
        }
    }


    /**
     * 添加对话记录
     * @param conversationId
     * @param messages
     */
       @Override
    public void add(String conversationId, List<Message> messages) {
        List<Message> conversationMessages = getOrCreateConversation(conversationId);
        conversationMessages.addAll(messages);
        saveConversation(conversationId, conversationMessages);
        log.info("会话 [{}] 写入 {} 条消息，当前累计 {} 条", conversationId, messages.size(), conversationMessages.size());
    }

    // 原 M6 写法（已注释保留）：
    // @Override
    // public List<Message> get(String conversationId, int lastN) {
    //     List<Message> allMessages = getOrCreateConversation(conversationId);
    //     return allMessages.stream()
    //             .skip(Math.max(0, allMessages.size() - lastN))
    //             .toList();
    // }

    /**
     * 获取对话记录
     * @param conversationId
     * @return
     */
    @Override
    public List<Message> get(String conversationId) {
        // 1.0.0 GA 的 ChatMemory 只保留 get(String)，窗口大小由 ChatMemory 实现自行控制
        List<Message> allMessages = getOrCreateConversation(conversationId);
        // 超出窗口时只返回最近 MAX_MESSAGES 条消息，保证 Prompt 中不携带过多旧历史
        if (allMessages.size() <= MAX_MESSAGES) {
            log.info("会话 [{}] 读取记忆 {} 条（未超窗口 {} 条）", conversationId, allMessages.size(), MAX_MESSAGES);
            return allMessages;
        }
        List<Message> windowMessages = new ArrayList<>(allMessages.subList(allMessages.size() - MAX_MESSAGES, allMessages.size()));
        log.info("会话 [{}] 读取记忆 {} 条，超出窗口 {} 条，仅返回最近 {} 条",
                conversationId, allMessages.size(), MAX_MESSAGES, windowMessages.size());
        return windowMessages;
    }

    @Override
    public void clear(String conversationId) {
        File file = getConversationFile(conversationId);
        if (file.exists()) {
            boolean deleted = file.delete();
            log.info("会话 [{}] 清空对话记忆文件，删除结果: {}", conversationId, deleted);
        } else {
            log.info("会话 [{}] 无对话记忆文件，无需清空", conversationId);
        }
    }

    /**
     * 获取或创建对话记录
     * @param conversationId
     * @return
     */
    private List<Message> getOrCreateConversation(String conversationId) {
        // 从文件中读取对话记录
        File file = getConversationFile(conversationId);
        List<Message> messages = new ArrayList<>();
        if (file.exists()) {
            try (Input input = new Input(new FileInputStream(file))) {
                messages = kryo.readObject(input, ArrayList.class);
            } catch (IOException e) {
                log.error("会话 [{}] 读取对话记忆失败: {}", conversationId, e.getMessage(), e);
            }
        }
        return messages;
    }

    /**
     * 保存对话记录到文件
     * @param conversationId
     * @param messages
     */
    private void saveConversation(String conversationId, List<Message> messages) {
        File file = getConversationFile(conversationId);
        try (Output output = new Output(new FileOutputStream(file))) {
            kryo.writeObject(output, messages);
        } catch (IOException e) {
            log.error("会话 [{}] 保存对话记忆失败: {}", conversationId, e.getMessage(), e);
        }
    }

    private File getConversationFile(String conversationId) {
        return new File(BASE_DIR, conversationId + ".kryo");
    }
}
