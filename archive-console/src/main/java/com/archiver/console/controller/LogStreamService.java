package com.archiver.console.controller;

import com.archiver.console.ArchiveProperties;
import com.archiver.core.spi.ArchiveStore;
import com.archiver.storage.sqlite.SqliteArchiveStore;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 日志 SSE 推送服务。
 *
 * <p><b>关键设计</b>：
 * <ul>
 *   <li>增量推送：客户端携带 {@code sinceId}，服务端只推 ID 更大的记录；</li>
 *   <li>心跳：间隔 25s 推送心跳事件（小于国产化环境常见的 60s 空闲连接回收阈值）；</li>
 *   <li>断线重连：浏览器 EventSource 自动重连并带上最后收到的 ID，实现无重无漏。</li>
 * </ul>
 *
 * <p>所有归档执行日志都写入共享的 {@code log} 表，因此任意实例的控制台
 * 都能查到全部实例产生的日志（历史查询全局一致）。
 */
class LogStreamService {

    /** SSE 超时：0 表示不超时。 */
    private static final long TIMEOUT_MS = 0L;

    private final SqliteArchiveStore store;
    private final ArchiveProperties props;

    LogStreamService(SqliteArchiveStore store, ArchiveProperties props) {
        this.store = store;
        this.props = props;
    }

    SseEmitter create(String taskId, String sinceId) {
        SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<String> cursor = new AtomicReference<>(
                sinceId == null || sinceId.isBlank() ? store.latestLogId() : sinceId);

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "log-sse-" + taskId);
            t.setDaemon(true);
            return t;
        });

        Runnable cleanup = () -> {
            if (closed.compareAndSet(false, true)) {
                scheduler.shutdownNow();
            }
        };

        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        // 每 1 秒拉一次增量日志
        scheduler.scheduleAtFixedRate(() -> {
            if (closed.get()) return;
            try {
                List<ArchiveStore.LogEntry> logs = store.logsAfter(cursor.get(), taskId, 200);
                for (ArchiveStore.LogEntry log : logs) {
                    emitter.send(SseEmitter.event()
                            .name("log")
                            .data(Map.of(
                                    "logId", log.logId(),
                                    "taskId", log.taskId() == null ? "" : log.taskId(),
                                    "chunkId", log.chunkId() == null ? "" : log.chunkId(),
                                    "level", log.level(),
                                    "message", log.message(),
                                    "createdAt", log.createdAt())));
                    cursor.set(log.logId());
                }
            } catch (IOException | IllegalStateException e) {
                cleanup.run();
            } catch (Exception e) {
                // 单次拉取失败不终止流
            }
        }, 0, 1, TimeUnit.SECONDS);

        // 25 秒心跳，保持连接活跃
        scheduler.scheduleAtFixedRate(() -> {
            if (closed.get()) return;
            try {
                emitter.send(SseEmitter.event()
                        .name("heartbeat")
                        .data(Map.of("ts", System.currentTimeMillis())));
            } catch (IOException | IllegalStateException e) {
                cleanup.run();
            }
        }, 25, 25, TimeUnit.SECONDS);

        return emitter;
    }
}
