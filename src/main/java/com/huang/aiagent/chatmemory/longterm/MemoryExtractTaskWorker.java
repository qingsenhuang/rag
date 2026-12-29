package com.huang.aiagent.chatmemory.longterm;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 长期记忆抽取任务的后台 Worker：
 * 定时轮询任务表，抢占待处理任务，调用长期记忆服务完成抽取与冲突处理；
 * 失败时按指数退避重试，超过最大重试次数后标记为 failed（死信）。
 */
@Component
@Slf4j
public class MemoryExtractTaskWorker {

    private final MemoryExtractTaskRepository taskRepository;
    private final LongTermMemoryService longTermMemoryService;
    private final int batchSize;
    private final long baseBackoffSeconds;

    public MemoryExtractTaskWorker(MemoryExtractTaskRepository taskRepository,
                                   LongTermMemoryService longTermMemoryService,
                                   @Value("${app.memory.long-term.task-batch-size:5}") int batchSize,
                                   @Value("${app.memory.long-term.task-backoff-seconds:30}") long baseBackoffSeconds) {
        this.taskRepository = taskRepository;
        this.longTermMemoryService = longTermMemoryService;
        this.batchSize = batchSize;
        this.baseBackoffSeconds = baseBackoffSeconds;
    }

    /**
     * 定时轮询并处理到期任务（间隔由 app.memory.long-term.task-poll-interval-ms 配置）
     */
    @Scheduled(fixedDelayString = "${app.memory.long-term.task-poll-interval-ms:3000}")
    public void pollAndProcess() {
        try {
            int resetCount = taskRepository.resetStuckProcessingTasks();
            if (resetCount > 0) {
                log.warn("[长期记忆任务] 重置超时 processing 任务 {} 条为 pending", resetCount);
            }
            List<MemoryExtractTaskRepository.Task> tasks = taskRepository.findDueTasks(batchSize);
            for (MemoryExtractTaskRepository.Task task : tasks) {
                if (!taskRepository.claim(task.id())) {
                    continue;
                }
                processTask(task);
            }
        } catch (Exception e) {
            // 轮询异常不能影响调度线程继续运行
            log.error("[长期记忆任务] 轮询任务失败: {}", e.getMessage(), e);
        }
    }

    private void processTask(MemoryExtractTaskRepository.Task task) {
        try {
            int changed = longTermMemoryService.remember(task.userId(), task.identityStatus(), task.chatId(),
                    task.userMessage(), task.assistantMessage());
            taskRepository.markDone(task.id());
            log.info("[长期记忆任务] 任务完成：id={}，变更 {} 条", task.id(), changed);
        } catch (Exception e) {
            int retryCount = task.retryCount() + 1;
            // 指数退避：基础间隔 * 2^(重试次数-1)，上限 32 倍
            long backoffSeconds = baseBackoffSeconds * (1L << Math.min(retryCount - 1, 5));
            taskRepository.markFailed(task.id(), retryCount, task.maxRetry(), e.getMessage(), backoffSeconds);
            if (retryCount >= task.maxRetry()) {
                log.error("[长期记忆任务] 任务重试耗尽，进入死信：id={}，重试 {} 次，原因：{}",
                        task.id(), retryCount, e.getMessage());
            } else {
                log.error("[长期记忆任务] 任务执行失败：id={}，第 {} 次失败，{} 秒后重试，原因：{}",
                        task.id(), retryCount, backoffSeconds, e.getMessage());
            }
        }
    }
}
