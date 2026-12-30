package com.huang.aiagent.app;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.huang.aiagent.advisor.BannedWordAdvisor;
import com.huang.aiagent.advisor.MyCustomAdvisor;
import com.huang.aiagent.chatmemory.longterm.LongTermMemoryService;
import com.huang.aiagent.chatmemory.longterm.MemoryExtractTaskRepository;
import com.huang.aiagent.chatmemory.shortterm.ChatStatusManager;
// 旧版基于文件的短期记忆方案（已注释保留）：
// import com.huang.aiagent.chatmemory.shortterm.FileBasedChatMemory;
import com.huang.aiagent.chatmemory.shortterm.PgChatMemory;
import com.huang.aiagent.conversation.ConversationService;
import com.huang.aiagent.llm.ChatClientRegistry;
import com.huang.aiagent.rag.LoveAppRagCustomAdvisorFactory;
import com.huang.aiagent.rag.PgVectorStoreConfig;
import com.huang.aiagent.rag.QueryRewriter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;

import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
// 旧版异步写入直接使用 CompletableFuture（已注释保留，现改为 PG 任务表 + 定时 Worker）：
// import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * @Author huang
 **/

/**
 * AI恋爱应用助手
 */
@Component
@Slf4j
public class LoveApp {

    private static final String CHAT_MEMORY_RETRIEVE_SIZE_KEY = "retrieveSize";
    private static final String CHAT_MEMORY_CONVERSATION_ID_KEY = "conversationId";
    // 默认模型标识：未调用切换接口、或传 default 时，走 Spring AI 配置的默认模型
    private static final String DEFAULT_MODEL_KEY = "default";
    // 默认用户标识：未显式传入 userId 时使用，保证所有对话入口默认启用长期记忆
    private static final String DEFAULT_USER_ID = "default";

    // 改为可重建：切换模型时重新构建 ChatClient，保证沿用同一套 System Prompt 与 Advisor
    private volatile ChatClient chatClient;
    private final String systemPrompt;
    private final String reportPromptTemplate;
    // 构建 ChatClient 所需的基础依赖
    private final ChatModel dashscopeChatModel;
    private final ChatMemory chatMemory;
    // 当前使用的模型别名（对应 app.ai.models 的 key）；为 null 表示未切换，使用默认模型
    private volatile String currentModelKey;

    @jakarta.annotation.Resource
    private ChatClientRegistry chatClientRegistry;

    @jakarta.annotation.Resource
    private QueryRewriter queryRewriter;

    @jakarta.annotation.Resource
    private ToolCallback[] allTools;

    // 会话身份状态管理器：记录并持久化会话身份，身份切换时切换到对应身份的记忆分桶
    @jakarta.annotation.Resource
    private ChatStatusManager chatStatusManager;

    // 用户长期记忆服务：对话前召回、对话后异步抽取写入
    @jakarta.annotation.Resource
    private LongTermMemoryService longTermMemoryService;

    // 长期记忆抽取任务表：对话结束后同步入队，由后台 Worker 异步消费并支持失败重试
    @jakarta.annotation.Resource
    private MemoryExtractTaskRepository memoryExtractTaskRepository;

    // 历史会话持久化：把每轮用户/助手消息写入 PostgreSQL，供前端侧边栏查询与切换
    @jakarta.annotation.Resource
    private ConversationService conversationService;

    /**
     * 对话前准备记忆：
     * 1. 识别本次身份并记录到身份状态管理器（持久化，重启后可恢复）；
     * 2. 身份切换不再清空短期记忆、也不归档长期记忆：短期记忆按 chatId + 身份分桶隔离，
     *    长期记忆召回按身份过滤，切换只换桶不删历史，秒切回旧身份可完整恢复对话
     *
     * @param chatId  会话 ID
     * @param status  接口传入的可选身份（单身/恋爱/已婚），为空时按提问关键词推断
     * @param message 用户本次提问
     * @return 本次识别出的身份状态，未识别到时返回 null
     */
    private String prepareChatMemory(String chatId, String status, String message) {
        String resolvedStatus = chatStatusManager.resolveStatus(status, message);
        if (resolvedStatus == null) {
            // 身份兜底：本次无法识别身份时，沿用该会话已记录的身份，避免长期记忆召回丢失身份过滤
            String fallbackStatus = chatStatusManager.getStatus(chatId);
            log.info("会话 [{}] 本次未识别到身份状态（传入 status=[{}]），沿用现有对话记忆；兜底身份=[{}]{}",
                    chatId, status, fallbackStatus,
                    fallbackStatus == null ? "（无历史身份，长期记忆仅召回未标记身份的通用记忆）" : "");
            return fallbackStatus;
        }
        String previousStatus = chatStatusManager.getStatus(chatId);
        log.info("会话 [{}] 本次识别身份为 [{}]，历史身份为 [{}]，开始校验是初始化还是切换",
                chatId, resolvedStatus, previousStatus);
        if (chatStatusManager.checkStatusChanged(chatId, resolvedStatus)) {
            // 身份切换只切换短期记忆分桶，不清空历史；旧身份对话记忆保留在各自分桶文件中，切回即可恢复
            log.info("会话 [{}] 身份切换为 [{}]，短期记忆切换到新身份分桶（历史分桶保留，不清空、不归档长期记忆）",
                    chatId, resolvedStatus);
        } else if (previousStatus == null) {
            // 首次识别身份属于初始化：只记录身份，不清空会话中已有的对话记忆
            log.info("会话 [{}] 首次识别身份为 [{}]，按初始化处理，不清空已有对话记忆", chatId, resolvedStatus);
        }
        return resolvedStatus;
    }

    /**
     * 构造按身份分桶的短期记忆会话 ID：同一 chatId 下不同身份各自独立保存对话记忆，
     * 身份切换只切换读取的桶，不删除任何历史，切回旧身份时历史可完整恢复
     */
    private String buildMemoryConversationId(String chatId, String identityStatus) {
        return chatId + "__" + (identityStatus == null || identityStatus.isBlank() ? "未识别" : identityStatus);
    }

    /**
     * 构建带长期记忆的系统提示词：按用户 + 身份 + 当前问题向量召回长期记忆并拼接到系统提示后
     *
     * @param userId         用户标识（为空时不召回）
     * @param identityStatus 当前身份
     * @param query          用户本次提问
     * @return 拼接了长期记忆的系统提示词；未召回时返回原始 systemPrompt
     */
    private String buildSystemPromptWithLongTermMemory(String userId, String identityStatus, String query) {
        List<String> memories = longTermMemoryService.retrieve(userId, identityStatus, query);
        if (memories.isEmpty()) {
            return systemPrompt;
        }
        String memoryBlock = memories.stream()
                .map(memory -> "- " + memory)
                .collect(Collectors.joining("\n"));
        log.info("[长期记忆] 将 {} 条长期记忆注入系统提示词：userId={}", memories.size(), userId);
        return systemPrompt + "\n\n以下是该用户的长期记忆，回答时请自然参考，不要生硬复述：\n" + memoryBlock;
    }

    /**
     * 对话结束后把长期记忆抽取任务可靠写入任务表，由后台 Worker 异步抽取并支持失败重试
     * （原实现直接 CompletableFuture.runAsync 无队列无重试，进程退出会丢任务，已注释保留在下方）
     */
    private void rememberLongTermMemoryAsync(String userId, String identityStatus, String chatId,
                                             String userMessage, String assistantMessage) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        try {
            memoryExtractTaskRepository.enqueue(userId, identityStatus, chatId, userMessage, assistantMessage);
        } catch (Exception e) {
            log.error("[长期记忆任务] 入队失败，本轮长期记忆将不会写入: {}", e.getMessage(), e);
        }
        // 原实现（已注释保留）：
        // CompletableFuture.runAsync(() -> {
        //     try {
        //         longTermMemoryService.remember(userId, identityStatus, chatId, userMessage, assistantMessage);
        //     } catch (Exception e) {
        //         log.error("[长期记忆] 异步抽取记忆失败: {}", e.getMessage(), e);
        //     }
        // });
    }

    /**
     * 手动清空指定会话的对话记忆与身份状态（供接口调用）
     * 清空该会话下所有身份分桶的短期记忆，长期记忆不受影响
     */
    public void clearChatMemory(String chatId) {
        if (chatMemory instanceof PgChatMemory pgChatMemory) {
            pgChatMemory.clearAllForChat(chatId);
        } else {
            chatMemory.clear(chatId);
        }
        chatStatusManager.remove(chatId);
        log.info("会话 [{}] 对话记忆已清空", chatId);
    }


    //    public LoveApp(ChatModel dashscopeChatModel) {
//        ChatMemory chatMemory = new InMemoryChatMemory();
//        chatClient = ChatClient.builder(dashscopeChatModel)
//                .defaultSystem(SYSTEM_PROMPT)
//
//                .defaultAdvisors(new MessageChatMemoryAdvisor(chatMemory),
//                        // 添加自定义 Advisor
//                        new MyCustomAdvisor()
//                        // 添加 Re2 Advisor
//                     //   new ReReadingAdvisor()
//                )
//                .build();
//    }
    public LoveApp(ChatModel dashscopeChatModel,
                   PgChatMemory pgChatMemory,
                   @Value("classpath:prompts/love-system.st") Resource systemPromptResource,
                   @Value("classpath:prompts/love-report.st") Resource reportPromptResource) {
        // 从资源文件加载 Prompt 模板
        this.systemPrompt = readResource(systemPromptResource);
        this.reportPromptTemplate = readResource(reportPromptResource);
        this.dashscopeChatModel = dashscopeChatModel;
        // 默认不指定模型，完全沿用 Spring AI 配置的默认模型，不调用切换接口时保持原有行为
        this.currentModelKey = null;

        // 原基于文件的短期记忆方案（已注释保留）：
        // String fileDir = System.getProperty("user.dir") + "/tmp/chat-memory";
        // this.chatMemory = new FileBasedChatMemory(fileDir);
        // 新版：短期记忆改为 PostgreSQL 会话存储 + token 预算窗口（切换模型时复用同一个记忆实例，保留历史对话）
        this.chatMemory = pgChatMemory;
        this.chatClient = buildChatClient(null);
    }

    /**
     * 构建恋爱应用的 ChatClient（带 System Prompt、违禁词校验、文件对话记忆）
     * @param modelName 指定模型名；为空时使用 Spring AI 默认配置的模型
     */
    private ChatClient buildChatClient(String modelName) {
        ChatClient.Builder builder = ChatClient.builder(dashscopeChatModel)
                .defaultSystem(systemPrompt)
                .defaultAdvisors(
                        // 违禁词校验，优先级最高，命中直接拦截
                        new BannedWordAdvisor(),
                        // 原 M6 写法（已注释保留）：new MessageChatMemoryAdvisor(chatMemory)
                        MessageChatMemoryAdvisor.builder(chatMemory).build()
                );
        if (modelName != null) {
            // 1.0.0 GA 的 DashScopeChatOptions 通过 setModel 指定模型
            DashScopeChatOptions options = new DashScopeChatOptions();
            options.setModel(modelName);
            builder.defaultOptions(options);
        }
        return builder.build();
    }

    /**
     * 运行时切换内置大模型（模型别名来自 app.ai.models 配置）
     * 切换后对所有方法生效（普通对话、报告、RAG），无需重启；
     * 传入 default 可恢复为 Spring AI 配置的默认模型
     */
    public synchronized void switchModel(String modelKey) {
        // 传入 default 或空值时恢复默认模型，不指定任何模型选项
        if (modelKey == null || modelKey.isBlank() || DEFAULT_MODEL_KEY.equalsIgnoreCase(modelKey)) {
            this.chatClient = buildChatClient(null);
            this.currentModelKey = null;
            log.info("恋爱应用恢复默认模型: {}", getCurrentModelName());
            return;
        }
        String modelName = chatClientRegistry.getModelName(modelKey);
        this.chatClient = buildChatClient(modelName);
        this.currentModelKey = modelKey;
        log.info("恋爱应用切换模型: [{}] -> {}", modelKey, modelName);
    }

    /**
     * 当前使用的模型别名；未切换时返回 default
     */
    public String getCurrentModelKey() {
        return currentModelKey == null ? DEFAULT_MODEL_KEY : currentModelKey;
    }

    /**
     * 当前使用的实际模型名；未切换时读取 Spring AI 配置的默认模型
     */
    public String getCurrentModelName() {
        if (currentModelKey != null) {
            return chatClientRegistry.getModelName(currentModelKey);
        }
        return dashscopeChatModel.getDefaultOptions() != null
                ? dashscopeChatModel.getDefaultOptions().getModel()
                : DEFAULT_MODEL_KEY;
    }

    public String doChat(String message, String chatId) {
        return doChat(message, chatId, null, DEFAULT_USER_ID);
    }

    /**
     * 普通对话（支持可选身份参数 status，身份切换时自动切换到对应身份的记忆分桶）
     */
    public String doChat(String message, String chatId, String status) {
        return doChat(message, chatId, status, DEFAULT_USER_ID);
    }

    /**
     * 普通对话（完整版：带 userId 时启用长期记忆召回与异步抽取）
     */
    public String doChat(String message, String chatId, String status, String userId) {
        String identityStatus = prepareChatMemory(chatId, status, message);
        String memoryConversationId = buildMemoryConversationId(chatId, identityStatus);
        log.info("【本次调用模型】modelName: {}", getCurrentModelName());
        String systemWithMemory = buildSystemPromptWithLongTermMemory(userId, identityStatus, message);
        conversationService.recordUserMessage(chatId, "love", userId, message);
        ChatResponse response = chatClient
                .prompt()
                .system(systemWithMemory)
                .user(message)
                // 原 M6 写法（已注释保留）：
                // .advisors(spec -> spec.param(CHAT_MEMORY_CONVERSATION_ID_KEY, chatId)
                //         .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 10))
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, memoryConversationId))
                .call()
              //  .entity()
                .chatResponse();
        String content = response.getResult().getOutput().getText();
        log.info("content: {}", content);
        rememberLongTermMemoryAsync(userId, identityStatus, chatId, message, content);
        conversationService.recordAssistantMessage(chatId, content, "done");
        return content;
    }

    /**
     * 情感分析报告
     */
    record LoveReport(String title, List<String> suggestions) {
    }

    public LoveReport doChatWithReport(String message, String chatId, String username) {
        return doChatWithReport(message, chatId, username, DEFAULT_USER_ID);
    }

    /**
     * 情感分析报告（带 userId 时启用长期记忆）
     */
    public LoveReport doChatWithReport(String message, String chatId, String username, String userId) {
        String identityStatus = prepareChatMemory(chatId, null, message);
        String memoryConversationId = buildMemoryConversationId(chatId, identityStatus);
        log.info("【本次调用模型】modelName: {}", getCurrentModelName());
        // 渲染报告模板中的 {username} 变量
        String reportSystemPrompt = new PromptTemplate(reportPromptTemplate)
                .render(Map.of("username", username));
        String systemWithMemory = buildSystemPromptWithLongTermMemory(userId, identityStatus, message);
        conversationService.recordUserMessage(chatId, "love", userId, message);
        LoveReport loveReport = chatClient
                .prompt()
                .system(systemWithMemory + reportSystemPrompt)
                .user(message)

                // 原 M6 写法（已注释保留）：
                // .advisors(spec -> spec.param(CHAT_MEMORY_CONVERSATION_ID_KEY, chatId)
                //         .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 10))


                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, memoryConversationId))
                .call()
                .entity(LoveReport.class);
        log.info("loveReport: {}", loveReport);
        rememberLongTermMemoryAsync(userId, identityStatus, chatId, message, String.valueOf(loveReport));
        conversationService.recordAssistantMessage(chatId, String.valueOf(loveReport), "done");
        return loveReport;
    }

    private static String readResource(Resource resource) {
        try {
            return resource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("加载 Prompt 模板失败: " + resource.getDescription(), e);
        }
    }


    @jakarta.annotation.Resource
    private VectorStore loveAppVectorStore;

    @jakarta.annotation.Resource
    private Advisor loveAppRagCloudAdvisor;

    // PG 知识库问答 Advisor（QuestionAnswerAdvisor）
    @jakarta.annotation.Resource
    private Advisor loveAppQuestionAnswerAdvisor;

    // 带引用标注的 RAG Advisor（把检索资料编号为 [1][2]... 并在回答中标注来源）
    @jakarta.annotation.Resource
    private Advisor loveAppRagCitationAdvisor;

    // 混合检索版 RAG Advisor（PGVector 优先，未命中降级 MySQL candidate_info）
    @jakarta.annotation.Resource
    private Advisor loveAppHybridRagAdvisor;

    @Autowired
    VectorStore vectorStore;

    /**
     * 与AI对话，应用RAG
     * @param message
     * @param chatId
     * @return
     */
    public String doChatWithRag(String message, String chatId) {
        return doChatWithRag(message, chatId, null, DEFAULT_USER_ID);
    }

    /**
     * RAG 对话（支持可选身份参数 status，身份切换时自动切换到对应身份的记忆分桶）
     */
    public String doChatWithRag(String message, String chatId, String status) {
        return doChatWithRag(message, chatId, status, DEFAULT_USER_ID);
    }

    /**
     * RAG 对话（完整版：带 userId 时启用长期记忆召回与异步抽取）
     */
    public String doChatWithRag(String message, String chatId, String status, String userId) {
        String identityStatus = prepareChatMemory(chatId, status, message);
        String memoryConversationId = buildMemoryConversationId(chatId, identityStatus);
        log.info("【本次调用模型】modelName: {}", getCurrentModelName());

        String rewritterMessage = queryRewriter.doQueryRewrite(message);
        String systemWithMemory = buildSystemPromptWithLongTermMemory(userId, identityStatus, message);
        conversationService.recordUserMessage(chatId, "love", userId, message);

        ChatResponse chatResponse = chatClient
               .prompt()
                .system(systemWithMemory)
                .user(rewritterMessage)
                // 原 M6 写法（已注释保留）：
                // .advisors(spec -> spec.param(CHAT_MEMORY_CONVERSATION_ID_KEY, chatId)
                //         .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 10))
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, memoryConversationId))
                // 开启日志，便于观察效果
                .advisors(new MyCustomAdvisor())
                // 应用知识库问答（PGVector 向量库，替代原内存向量库；VectorStore 需包装成 Advisor 才能挂载）
            //   .advisors(new QuestionAnswerAdvisor(vectorStore))
                // PG 知识库问答 Advisor（QuestionAnswerAdvisor 的 Bean 化写法，不带引用标注）
            //  .advisors(loveAppQuestionAnswerAdvisor)
                // 混合检索版 Advisor：PGVector 未命中时降级查询 MySQL candidate_info，都未命中再走大模型自身回答
             //  .advisors(loveAppHybridRagAdvisor)
                // 带引用标注的 RAG Advisor：检索资料带 [编号]+来源，回答中用 [编号] 标明引用
                // （与上面的知识库问答 Advisor 二选一，不要同时挂载，避免重复检索）
            //  .advisors(loveAppRagCitationAdvisor)

                // 应用知识库问答（本地内存知识库）
          .advisors(new QuestionAnswerAdvisor(loveAppVectorStore))
                // 应用增强检索服务（云知识库服务）
                //.advisors(loveAppRagCloudAdvisor)
                //自定义上下文查询增强器
//                .advisors(
//                        LoveAppRagCustomAdvisorFactory.createLoveAppRagCustomAdvisor(
//                                vectorStore, "单身")
//                )

                .call()
                .chatResponse();
        String content = chatResponse.getResult().getOutput().getText();
        log.info("doChatWithRag content: {}", content);
        rememberLongTermMemoryAsync(userId, identityStatus, chatId, message, content);
        conversationService.recordAssistantMessage(chatId, content, "done");
        return content;
    }

    /**
     * 与AI对话，应用RAG（带引用标注机制，回答中用 [1][2] 标明引用来源）
     * @param message
     * @param chatId
     * @return
     */
    public String doChatWithRagCitation(String message, String chatId) {
        return doChatWithRagCitation(message, chatId, null, DEFAULT_USER_ID);
    }

    /**
     * RAG 对话（带引用标注，支持可选身份参数 status，身份切换时自动切换到对应身份的记忆分桶）
     */
    public String doChatWithRagCitation(String message, String chatId, String status) {
        return doChatWithRagCitation(message, chatId, status, DEFAULT_USER_ID);
    }

    /**
     * RAG 对话（带引用标注，完整版：带 userId 时启用长期记忆召回与异步抽取）
     */
    public String doChatWithRagCitation(String message, String chatId, String status, String userId) {
        String identityStatus = prepareChatMemory(chatId, status, message);
        String memoryConversationId = buildMemoryConversationId(chatId, identityStatus);
        log.info("【本次调用模型】modelName: {}", getCurrentModelName());
        String rewritterMessage = queryRewriter.doQueryRewrite(message);
        String systemWithMemory = buildSystemPromptWithLongTermMemory(userId, identityStatus, message);
        conversationService.recordUserMessage(chatId, "love", userId, message);

        ChatResponse chatResponse = chatClient
                .prompt()
                .system(systemWithMemory)
                .user(rewritterMessage)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, memoryConversationId))
                // 开启日志，便于观察效果
                .advisors(new MyCustomAdvisor())
                // 带引用标注的 RAG Advisor：基于 PGVector 检索，给资料编号并附来源
                .advisors(loveAppRagCitationAdvisor)
                .call()
                .chatResponse();
        String content = chatResponse.getResult().getOutput().getText();
        log.info("doChatWithRagCitation content: {}", content);
        rememberLongTermMemoryAsync(userId, identityStatus, chatId, message, content);
        conversationService.recordAssistantMessage(chatId, content, "done");
        return content;
    }

    /**
     * 与AI对话，应用工具
     * @param message
     * @param chatId
     * @return
     */
    public String doChatWithTools(String message, String chatId) {
        return doChatWithTools(message, chatId, DEFAULT_USER_ID);
    }

    /**
     * 工具对话（带 userId 时启用长期记忆）
     */
    public String doChatWithTools(String message, String chatId, String userId) {
        String identityStatus = prepareChatMemory(chatId, null, message);
        String memoryConversationId = buildMemoryConversationId(chatId, identityStatus);
        String systemWithMemory = buildSystemPromptWithLongTermMemory(userId, identityStatus, message);
        conversationService.recordUserMessage(chatId, "tools", userId, message);
        ChatResponse response = chatClient
                .prompt()
                .system(systemWithMemory)
                .user(message)
                // 原 M6 写法（已注释保留）：.param(CHAT_MEMORY_CONVERSATION_ID_KEY, chatId)
                // 1.0.0 GA 必须使用 ChatMemory.CONVERSATION_ID 作为会话 ID 键，否则会退化为随机 UUID 导致清空逻辑错位
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, memoryConversationId))
                // 开启日志，便于观察效果
                .advisors(new MyCustomAdvisor())
                .toolCallbacks(allTools)
                .call()
                .chatResponse();
        String content = response.getResult().getOutput().getText();
        log.info("content: {}", content);
        rememberLongTermMemoryAsync(userId, identityStatus, chatId, message, content);
        conversationService.recordAssistantMessage(chatId, content, "done");
        return content;
    }

    @jakarta.annotation.Resource
    private ToolCallbackProvider toolCallbackProvider;

    public String doChatWithMcp(String message, String chatId) {
        return doChatWithMcp(message, chatId, DEFAULT_USER_ID);
    }

    /**
     * MCP 对话（带 userId 时启用长期记忆）
     */
    public String doChatWithMcp(String message, String chatId, String userId) {
        String identityStatus = prepareChatMemory(chatId, null, message);
        String memoryConversationId = buildMemoryConversationId(chatId, identityStatus);
        String systemWithMemory = buildSystemPromptWithLongTermMemory(userId, identityStatus, message);
        conversationService.recordUserMessage(chatId, "love", userId, message);
        ChatResponse response = chatClient
                .prompt()
                .system(systemWithMemory)
                .user(message)
                // 原 M6 写法（已注释保留）：.param(CHAT_MEMORY_CONVERSATION_ID_KEY, chatId)
                // 1.0.0 GA 必须使用 ChatMemory.CONVERSATION_ID 作为会话 ID 键，否则会退化为随机 UUID 导致清空逻辑错位
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, memoryConversationId))
                // 开启日志，便于观察效果
                .advisors(new MyCustomAdvisor())
                // 应用地图 MCP 与图片搜索 MCP
                .toolCallbacks(toolCallbackProvider)
                .call()
                .chatResponse();
        String content = response.getResult().getOutput().getText();
        log.info("content: {}", content);
        rememberLongTermMemoryAsync(userId, identityStatus, chatId, message, content);
        conversationService.recordAssistantMessage(chatId, content, "done");
        return content;
    }

    /**
     * 流式对话（按 chatId 复用短期记忆分桶，并把用户/助手消息持久化到历史会话表）
     */
    public Flux<String> doChatByStream(String message, String chatId) {
        String effectiveChatId = chatId == null || chatId.isBlank() ? "default" : chatId.trim();
        // 复用该会话已记录的身份分桶，保证从其他模式切回或刷新后继续同一上下文
        String identityStatus = chatStatusManager.getStatus(effectiveChatId);
        String memoryConversationId = buildMemoryConversationId(effectiveChatId, identityStatus);
        conversationService.recordUserMessage(effectiveChatId, "love", DEFAULT_USER_ID, message);
        StringBuilder fullContent = new StringBuilder();
        AtomicReference<String> status = new AtomicReference<>("done");
        return chatClient
                .prompt()
                .user(message)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, memoryConversationId)
                        .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 10))
                .stream()
                .content()
                .doOnNext(fullContent::append)
                .doOnError(error -> status.set("error"))
                .doFinally(signalType -> {
                    if (signalType == SignalType.CANCEL) {
                        status.set("stopped");
                    }
                    String content = fullContent.toString();
                    // 用户主动中止且尚未产生任何内容时，不写入空助手消息
                    if (!content.isEmpty() || !"stopped".equals(status.get())) {
                        conversationService.recordAssistantMessage(effectiveChatId, content, status.get());
                    }
                });
    }


}
