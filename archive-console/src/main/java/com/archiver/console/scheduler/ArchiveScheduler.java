package com.archiver.console.scheduler;

import com.archiver.console.ArchiveProperties;
import com.archiver.console.service.ArchiveService;
import com.archiver.core.model.ArchiveTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 归档调度器。
 *
 * <p>按任务的 cron 表达式周期性触发归档。同时维护运行时标记，避免重复触发。
 */
@Component
public class ArchiveScheduler {

    private static final Logger log = LoggerFactory.getLogger(ArchiveScheduler.class);

    private final ArchiveService service;
    private final ArchiveProperties props;
    private final ConcurrentHashMap<String, AtomicBoolean> running = new ConcurrentHashMap<>();

    public ArchiveScheduler(ArchiveService service, ArchiveProperties props) {
        this.service = service;
        this.props = props;
    }

    /** 定时扫描：到点的任务触发执行。 */
    @Scheduled(fixedDelayString = "${archiving.scheduler.scan-interval-ms:30000}",
            initialDelayString = "${archiving.scheduler.scan-interval-ms:30000}")
    public void scan() {
        if (!props.getScheduler().isEnabled()) return;
        for (ArchiveTask task : service.listTasks()) {
            if (!task.enabled() || task.cron() == null || task.cron().isBlank()) continue;
            if (task.state() == ArchiveTask.State.PAUSED) continue;
            if (!isDue(task)) continue;

            AtomicBoolean flag = running.computeIfAbsent(task.taskId(), k -> new AtomicBoolean(false));
            if (!flag.compareAndSet(false, true)) continue;

            Thread t = new Thread(() -> {
                try {
                    log.info("触发归档任务 {} ({})", task.taskId(), task.name());
                    service.runTask(task.taskId());
                } catch (Exception e) {
                    log.error("任务 {} 执行异常", task.taskId(), e);
                } finally {
                    flag.set(false);
                }
            }, "archive-" + task.taskId());
            t.setDaemon(true);
            t.start();
        }
    }

    /**
     * 判断任务是否到达执行时间。
     *
     * <p>以"上次启动时间"为基准，计算下一个触发点是否已过。
     */
    private boolean isDue(ArchiveTask task) {
        try {
            CronExpression cron = CronExpression.parse(task.cron());
            LocalDateTime last = task.startedAt() == null ? null
                    : LocalDateTime.ofInstant(task.startedAt(), ZoneId.systemDefault());
            LocalDateTime now = LocalDateTime.now();
            if (last == null) return true;
            LocalDateTime next = cron.next(last);
            return next != null && !next.isAfter(now);
        } catch (Exception e) {
            log.warn("任务 {} 的 cron 表达式无效: {}", task.taskId(), task.cron());
            return false;
        }
    }

    /** 清理过期日志。 */
    @Scheduled(cron = "0 0 4 * * ?")
    public void purgeLogs() {
        try {
            int n = service.store().purgeLogs(props.getConsole().getLogRetentionDays());
            if (n > 0) log.info("清理过期日志 {} 条", n);
        } catch (Exception e) {
            log.warn("清理日志失败", e);
        }
    }
}
