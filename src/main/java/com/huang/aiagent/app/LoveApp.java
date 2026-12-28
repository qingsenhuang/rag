package com.huang.aiagent.app;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.huang.aiagent.advisor.BannedWordAdvisor;
import com.huang.aiagent.advisor.MyCustomAdvisor;
import com.huang.aiagent.chatmemory.ChatStatusManager;
import com.huang.aiagent.chatmemory.FileBasedChatMemory;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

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

    // 会话身份状态管理器：身份切换时清空旧记忆，避免单身/恋爱/已婚人设串上下文
    @jakarta.annotation.Resource
    private ChatStatusManager chatStatusManager;

    /**
     * 对话前准备记忆：识别本次身份，若与该会话历史身份不一致则清空旧对话记忆
     *
     * @param chatId  会话 ID
     * @param status  接口传入的可选身份（单身/恋爱/已婚），为空时按提问关键词推断
     * @param message 用户本次提问
     */
    private void prepareChatMemory(String chatId, String status, String message) {
        String resolvedStatus = chatStatusManager.resolveStatus(status, message);
        if (resolvedStatus == null) {
            log.info("会话 [{}] 本次未识别到身份状态，沿用现有对话记忆", chatId);
            return;
        }
        log.info("会话 [{}] 本次识别身份为 [{}]，开始校验是否切换", chatId, resolvedStatus);
        if (chatStatusManager.checkStatusChanged(chatId, resolvedStatus)) {
            boolean hasHistory = !chatMemory.get(chatId).isEmpty();
            chatMemory.clear(chatId);
            if (hasHistory) {
                log.info("会话 [{}] 身份切换为 [{}]，已清空旧对话记忆", chatId, resolvedStatus);
            }
        }
    }

    /**
     * 手动清空指定会话的对话记忆与身份状态（供接口调用）
     */
    public void clearChatMemory(String chatId) {
        chatMemory.clear(chatId);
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
                   @Value("classpath:prompts/love-system.st") Resource systemPromptResource,
                   @Value("classpath:prompts/love-report.st") Resource reportPromptResource) {
        // 从资源文件加载 Prompt 模板
        this.systemPrompt = readResource(systemPromptResource);
        this.reportPromptTemplate = readResource(reportPromptResource);
        this.dashscopeChatModel = dashscopeChatModel;
        // 默认不指定模型，完全沿用 Spring AI 配置的默认模型，不调用切换接口时保持原有行为
        this.currentModelKey = null;

        // 初始化基于文件的对话记忆（切换模型时复用同一个记忆实例，保留历史对话）
        String fileDir = System.getProperty("user.dir") + "/tmp/chat-memory";
        this.chatMemory = new FileBasedChatMemory(fileDir);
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
        return doChat(message, chatId, null);
    }

    /**
     * 普通对话（支持可选身份参数 status，身份切换时自动清空旧记忆）
     */
    public String doChat(String message, String chatId, String status) {
        prepareChatMemory(chatId, status, message);
        log.info("【本次调用模型】modelName: {}", getCurrentModelName());
        ChatResponse response = chatClient
                .prompt()
                .user(message)
                // 原 M6 写法（已注释保留）：
                // .advisors(spec -> spec.param(CHAT_MEMORY_CONVERSATION_ID_KEY, chatId)
                //         .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 10))
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, chatId))
                .call()
              //  .entity()
                .chatResponse();
        String content = response.getResult().getOutput().getText();
        log.info("content: {}", content);
        return content;
    }

    /**
     * 情感分析报告
     */
    record LoveReport(String title, List<String> suggestions) {
    }

    public LoveReport doChatWithReport(String message, String chatId, String username) {
        prepareChatMemory(chatId, null, message);
        log.info("【本次调用模型】modelName: {}", getCurrentModelName());
        // 渲染报告模板中的 {username} 变量
        String reportSystemPrompt = new PromptTemplate(reportPromptTemplate)
                .render(Map.of("username", username));
        LoveReport loveReport = chatClient
                .prompt()
                .system(systemPrompt + reportSystemPrompt)
                .user(message)

                // 原 M6 写法（已注释保留）：
                // .advisors(spec -> spec.param(CHAT_MEMORY_CONVERSATION_ID_KEY, chatId)
                //         .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 10))


                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, chatId))
                .call()
                .entity(LoveReport.class);
        log.info("loveReport: {}", loveReport);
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
        return doChatWithRag(message, chatId, null);
    }

    /**
     * RAG 对话（支持可选身份参数 status，身份切换时自动清空旧记忆）
     */
    public String doChatWithRag(String message, String chatId, String status) {
        prepareChatMemory(chatId, status, message);
        log.info("【本次调用模型】modelName: {}", getCurrentModelName());

        String rewritterMessage = queryRewriter.doQueryRewrite(message);

        ChatResponse chatResponse = chatClient
               .prompt()
                .user(rewritterMessage)
                // 原 M6 写法（已注释保留）：
                // .advisors(spec -> spec.param(CHAT_MEMORY_CONVERSATION_ID_KEY, chatId)
                //         .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 10))
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, chatId))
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
        return content;
    }

    /**
     * 与AI对话，应用RAG（带引用标注机制，回答中用 [1][2] 标明引用来源）
     * @param message
     * @param chatId
     * @return
     */
    public String doChatWithRagCitation(String message, String chatId) {
        return doChatWithRagCitation(message, chatId, null);
    }

    /**
     * RAG 对话（带引用标注，支持可选身份参数 status，身份切换时自动清空旧记忆）
     */
    public String doChatWithRagCitation(String message, String chatId, String status) {
        prepareChatMemory(chatId, status, message);
        log.info("【本次调用模型】modelName: {}", getCurrentModelName());
        String rewritterMessage = queryRewriter.doQueryRewrite(message);

        ChatResponse chatResponse = chatClient
                .prompt()
                .user(rewritterMessage)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, chatId))
                // 开启日志，便于观察效果
                .advisors(new MyCustomAdvisor())
                // 带引用标注的 RAG Advisor：基于 PGVector 检索，给资料编号并附来源
                .advisors(loveAppRagCitationAdvisor)
                .call()
                .chatResponse();
        String content = chatResponse.getResult().getOutput().getText();
        log.info("doChatWithRagCitation content: {}", content);
        return content;
    }

    /**
     * 与AI对话，应用工具
     * @param message
     * @param chatId
     * @return
     */
    public String doChatWithTools(String message, String chatId) {
        prepareChatMemory(chatId, null, message);
        ChatResponse response = chatClient
                .prompt()
                .user(message)
                .advisors(spec -> spec.param(CHAT_MEMORY_CONVERSATION_ID_KEY, chatId)
                        .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 10))
                // 开启日志，便于观察效果
                .advisors(new MyCustomAdvisor())
                .tools(allTools)
                .call()
                .chatResponse();
        String content = response.getResult().getOutput().getText();
        log.info("content: {}", content);
        return content;
    }

    @jakarta.annotation.Resource
    private ToolCallbackProvider toolCallbackProvider;

    public String doChatWithMcp(String message, String chatId) {
        prepareChatMemory(chatId, null, message);
        ChatResponse response = chatClient
                .prompt()
                .user(message)
                .advisors(spec -> spec.param(CHAT_MEMORY_CONVERSATION_ID_KEY, chatId)
                        .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 10))
                // 开启日志，便于观察效果
                .advisors(new MyCustomAdvisor())
                // 应用地图 MCP 与图片搜索 MCP
                .toolCallbacks(toolCallbackProvider)
                .call()
                .chatResponse();
        String content = response.getResult().getOutput().getText();
        log.info("content: {}", content);
        return content;
    }



}
