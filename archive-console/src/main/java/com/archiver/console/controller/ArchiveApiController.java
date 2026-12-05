package com.archiver.console.controller;

import com.archiver.console.ArchiveProperties;
import com.archiver.console.service.ArchiveService;
import com.archiver.console.service.ThreadLocalOperator;
import com.archiver.core.engine.ArchiveEngine;
import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.model.DataSourceConfig;
import com.archiver.core.spi.ArchiveStore;
import com.archiver.storage.sqlite.SecretKeyMismatchException;
import com.archiver.storage.sqlite.SqliteArchiveStore;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 控制台 REST API。
 *
 * <p>统一响应格式：{@code {success, code, message, data}}。
 */
@RestController
@RequestMapping("/api")
public class ArchiveApiController {

    private final ArchiveService service;
    private final SqliteArchiveStore store;
    private final ArchiveProperties props;

    public ArchiveApiController(ArchiveService service, SqliteArchiveStore store,
                                ArchiveProperties props) {
        this.service = service;
        this.store = store;
        this.props = props;
    }

    // ── 概览 ───────────────────────────────────────────────────────────────

    @GetMapping("/overview")
    public Map<String, Object> overview() {
        return ok(service.overview());
    }

    // ── 数据源 ─────────────────────────────────────────────────────────────

    @GetMapping("/datasources")
    public Map<String, Object> listDataSources() {
        List<DataSourceConfig> list = service.listDataSources().stream()
                .map(DataSourceConfig::masked).toList();
        return ok(list);
    }

    @PostMapping("/datasources")
    public ResponseEntity<Map<String, Object>> saveDataSource(
            @RequestBody DataSourceRequest req) {
        try {
            String id = req.id() != null && !req.id().isBlank() ? req.id()
                    : "ds-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            // 编辑时密码留空 = 不修改（前端表单即如此提示）。
            // 注意：脱敏占位符 ******** 也按「不修改」处理——它只是展示值，绝不能写库。
            String password = req.password();
            boolean placeholder = password == null || password.isBlank()
                    || DataSourceConfig.MASK.equals(password);
            if (placeholder) {
                if (req.id() != null && !req.id().isBlank()) {
                    // 取旧密码：若旧密码因密钥不匹配解不开，这里会抛
                    // SecretKeyMismatchException，提示用户重新填写（而不是静默把密码清空）
                    DataSourceConfig old = service.findDataSource(req.id())
                            .orElseThrow(() -> new IllegalArgumentException("数据源不存在: " + req.id()));
                    password = old.password();
                } else {
                    // 新建数据源：占位符没有意义，按「未填密码」处理，
                    // 绝不能让它被当成真实密码写库
                    password = null;
                }
            }
            DataSourceConfig ds = DataSourceConfig.builder()
                    .id(id)
                    .name(req.name())
                    .dbType(req.dbType())
                    .jdbcUrl(req.jdbcUrl())
                    .username(req.username())
                    .password(password)
                    .bizSchema(req.bizSchema())
                    .coldSchema(req.coldSchema() != null && !req.coldSchema().isBlank()
                            ? req.coldSchema() : "ARC_COLD")
                    .enabled(true)
                    .createdAt(Instant.now())
                    .build();
            service.saveDataSource(ds);
            return ResponseEntity.ok(ok(ds.masked()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(fail("INVALID_REQUEST", e.getMessage()));
        }
    }

    @DeleteMapping("/datasources/{id}")
    public ResponseEntity<Map<String, Object>> deleteDataSource(
            @PathVariable String id,
            @RequestParam(required = false) String token) {
        if (!consumeToken(token, "DELETE_DATASOURCE", id)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(fail("CONFIRM_REQUIRED", "删除数据源属于危险操作，需要先获取并提交一次性确认令牌"));
        }
        service.deleteDataSource(id);
        return ResponseEntity.ok(ok(null));
    }

    // ── 确认令牌 ───────────────────────────────────────────────────────────

    /**
     * 申请一次性确认令牌。
     *
     * <p>危险操作（执行归档会删除热表数据、删除数据源）必须先调用本接口取令牌，
     * 再把令牌带到目标操作上；令牌一次性消费、限时有效、绑定操作人与目标对象。
     */
    @PostMapping("/confirm-tokens")
    public Map<String, Object> createConfirmToken(@RequestBody ConfirmTokenRequest req) {
        String action = req.action() == null ? "" : req.action();
        String token = store.createConfirmToken(ThreadLocalOperator.get(), action, req.targetId(),
                props.getConsole().getConfirmTokenTtlSeconds());
        return ok(Map.of("token", token, "action", action,
                "targetId", req.targetId() == null ? "" : req.targetId(),
                "expiresInSeconds", props.getConsole().getConfirmTokenTtlSeconds()));
    }

    /** 校验并消费确认令牌。 */
    private boolean consumeToken(String token, String action, String targetId) {
        if (token == null || token.isBlank()) return false;
        return store.consumeConfirmToken(token, ThreadLocalOperator.get(), action, targetId);
    }

    @PostMapping("/datasources/test")
    public Map<String, Object> testDataSource(@RequestBody DataSourceRequest req) {
        // 列表页的「测试连接」拿不到真实密码（展示时已脱敏为 ********），
        // 因此带 id 时从存储中取回真实密码；只有明确传了密码才用传入值。
        //
        // 关键约束：**绝不能把脱敏占位符 ******** 当成密码发给数据库**。
        // 那样只会得到误导性的「Access denied … (using password: YES)」，
        // 把「本地密钥不匹配、密码读不出来」伪装成「数据库密码错误」。
        String password = req.password();
        boolean placeholder = password == null || password.isBlank()
                || DataSourceConfig.MASK.equals(password);
        if (placeholder) {
            if (req.id() == null || req.id().isBlank()) {
                return ok(Map.of("success", false, "message",
                        "未提供密码：请填写数据库密码，或带上数据源 ID 由控制台读取已保存的密码"));
            }
            DataSourceConfig stored;
            try {
                stored = service.findDataSource(req.id()).orElse(null);
            } catch (SecretKeyMismatchException e) {
                return ok(Map.of("success", false, "message", e.getMessage()));
            }
            if (stored == null) {
                return ok(Map.of("success", false, "message",
                        "数据源不存在（id=" + req.id() + "），无法读取已保存的密码"));
            }
            // stored.password() 为 null 表示该数据源本就没配密码（如 SQLite），属正常情况
            password = stored.password();
        }
        DataSourceConfig ds = DataSourceConfig.builder()
                .id(req.id() != null && !req.id().isBlank() ? req.id() : "test")
                .name(req.name())
                .dbType(req.dbType())
                .jdbcUrl(req.jdbcUrl())
                .username(req.username())
                .password(password)
                .bizSchema(req.bizSchema())
                .coldSchema(req.coldSchema())
                .build();
        Map<String, Object> result = service.testDataSource(ds);
        return ok(result);
    }

    @GetMapping("/datasources/{id}/tables")
    public Map<String, Object> listTables(@PathVariable String id,
                                          @RequestParam(required = false) String schema) {
        try {
            return ok(service.listSourceTables(id, schema));
        } catch (Exception e) {
            return fail("QUERY_FAILED", e.getMessage());
        }
    }

    // ── 任务 ───────────────────────────────────────────────────────────────

    @GetMapping("/tasks")
    public Map<String, Object> listTasks() {
        return ok(service.listTasks().stream().map(service::taskBrief).toList());
    }

    @GetMapping("/tasks/{taskId}")
    public Map<String, Object> getTask(@PathVariable String taskId) {
        ArchiveTask t = service.findTask(taskId).orElse(null);
        if (t == null) return fail("TASK_NOT_FOUND", "任务不存在: " + taskId);
        Map<String, Object> data = new LinkedHashMap<>(service.taskBrief(t));
        data.put("config", t);
        // 结构性字段是否已锁定：前端据此禁用输入框并给出说明，
        // 而不是让用户填完再撞一个 400
        String lock = service.structuralLockReason(taskId);
        data.put("structuralLocked", lock != null);
        data.put("lockReason", lock == null ? "" : lock);
        return ok(data);
    }

    @PostMapping("/tasks")
    public ResponseEntity<Map<String, Object>> createTask(
            @RequestBody ArchiveService.TaskCreateRequest req) {
        try {
            return ResponseEntity.ok(ok(service.createTask(req)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(fail("INVALID_REQUEST", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(fail("CREATE_FAILED", e.getMessage()));
        }
    }

    /**
     * 更新任务配置。
     *
     * <p>部分更新：请求体中未提供的字段保持原值（包装类型 null 语义）。
     * 结构性字段（冷表、归档时间列、主键）仅在任务从未执行过时允许修改；
     * <b>保留期随时可改</b>（下次执行按「执行时刻 − 保留期」重算水位线）。
     * 详见 {@code ArchiveService#updateTask}。
     */
    @PutMapping("/tasks/{taskId}")
    public ResponseEntity<Map<String, Object>> updateTask(
            @PathVariable String taskId,
            @RequestBody ArchiveService.TaskUpdateRequest req) {
        try {
            return ResponseEntity.ok(ok(service.updateTask(taskId, req)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(fail("UPDATE_FAILED", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(fail("UPDATE_FAILED", e.getMessage()));
        }
    }

    /**
     * 删除任务。
     *
     * <p>属于危险操作：与「执行归档」「删除数据源」一致，必须先申请一次性确认令牌。
     * 只删除本地元数据（任务配置、分片、执行日志），<b>不触碰业务库</b>：
     * 热表数据不变，已归档到冷表的数据仍然保留。
     */
    @DeleteMapping("/tasks/{taskId}")
    public ResponseEntity<Map<String, Object>> deleteTask(
            @PathVariable String taskId,
            @RequestParam(required = false) String token) {
        if (!consumeToken(token, "DELETE_TASK", taskId)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(fail("CONFIRM_REQUIRED",
                            "删除归档任务属于危险操作，需要先获取并提交一次性确认令牌"));
        }
        try {
            service.deleteTask(taskId);
            return ResponseEntity.ok(ok(null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(fail("DELETE_FAILED", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(fail("DELETE_FAILED", e.getMessage()));
        }
    }

    @GetMapping("/tasks/{taskId}/chunks")
    public Map<String, Object> listChunks(@PathVariable String taskId,
                                          @RequestParam(required = false) String state) {
        List<ArchiveChunk> chunks = service.listChunks(taskId);
        if (state != null && !state.isBlank()) {
            chunks = chunks.stream()
                    .filter(c -> c.state().name().equals(state)).toList();
        }
        return ok(chunks);
    }

    @PostMapping("/tasks/{taskId}/actions/{action}")
    public ResponseEntity<Map<String, Object>> taskAction(
            @PathVariable String taskId, @PathVariable String action,
            @RequestParam(required = false) String token) {
        try {
            switch (action) {
                case "run" -> {
                    // 归档执行会 DELETE 热表数据，属于危险操作，必须二次确认
                    if (!consumeToken(token, "RUN_TASK", taskId)) {
                        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                                .body(fail("CONFIRM_REQUIRED",
                                        "执行归档会删除热表数据，需要先获取并提交一次性确认令牌"));
                    }
                    ArchiveEngine.RunResult r = service.runTask(taskId);
                    return ResponseEntity.ok(ok(r));
                }
                case "pause" -> {
                    service.pauseTask(taskId);
                    return ResponseEntity.ok(ok(null));
                }
                case "resume" -> {
                    service.resumeTask(taskId);
                    return ResponseEntity.ok(ok(null));
                }
                case "retry-failed" -> {
                    int n = service.retryFailedChunks(taskId);
                    return ResponseEntity.ok(ok(Map.of("resetChunks", n)));
                }
                default -> {
                    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                            .body(fail("UNKNOWN_ACTION", "未知操作: " + action));
                }
            }
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(fail("ACTION_FAILED", e.getMessage()));
        }
    }

    /** 分片计划预览（向导第 5 步）。 */
    @PostMapping("/tasks/plan-preview")
    public Map<String, Object> planPreview(@RequestBody PlanPreviewRequest req) {
        try {
            return ok(service.planPreview(req.datasourceId(), req.schema(), req.table(),
                    req.timeColumn(), req.pkColumn(), req.pkType(), req.chunkSize(),
                    req.retentionDays()));
        } catch (Exception e) {
            return fail("PLAN_FAILED", e.getMessage());
        }
    }

    // ── 日志 ───────────────────────────────────────────────────────────────

    @GetMapping("/logs")
    public Map<String, Object> queryLogs(@RequestParam(required = false) String taskId,
                                         @RequestParam(required = false) String level,
                                         @RequestParam(required = false) String keyword,
                                         @RequestParam(defaultValue = "1") int page,
                                         @RequestParam(defaultValue = "50") int size) {
        int max = props.getConsole().getMaxRowsPerPage();
        int limit = Math.min(Math.max(1, size), max);
        int offset = Math.max(0, (page - 1) * limit);
        List<ArchiveStore.LogEntry> logs = store.queryLogs(taskId, level, keyword, limit, offset);
        long total = store.countLogs(taskId, level, keyword);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("logs", logs);
        data.put("total", total);
        data.put("page", page);
        data.put("size", limit);
        return ok(data);
    }

    @GetMapping("/logs/stream")
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter logStream(
            @RequestParam(required = false) String taskId,
            @RequestParam(required = false) String sinceId) {
        return new LogStreamService(store, props).create(taskId, sinceId);
    }

    @GetMapping("/logs/latest-id")
    public Map<String, Object> latestLogId() {
        return ok(Map.of("sinceId", store.latestLogId()));
    }

    @PostMapping("/logs/purge")
    public Map<String, Object> purgeLogs() {
        int n = store.purgeLogs(props.getConsole().getLogRetentionDays());
        store.appendAudit(ThreadLocalOperator.get(), "PURGE_LOGS", null, n + " 条", true);
        return ok(Map.of("deleted", n));
    }

    // ── 审计 ───────────────────────────────────────────────────────────────

    @GetMapping("/audits")
    public Map<String, Object> listAudits(@RequestParam(defaultValue = "100") int limit) {
        return ok(store.listAudits(limit));
    }

    // ── 响应工具 ───────────────────────────────────────────────────────────

    static Map<String, Object> ok(Object data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", true);
        m.put("code", "OK");
        m.put("message", "");
        m.put("data", data);
        return m;
    }

    static Map<String, Object> fail(String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", false);
        m.put("code", code);
        m.put("message", message);
        m.put("data", null);
        return m;
    }

    /** 数据源请求。 */
    public record DataSourceRequest(String id, String name, String dbType, String jdbcUrl,
                                    String username, String password, String bizSchema,
                                    String coldSchema) {}

    /** 计划预览请求。 */
    public record PlanPreviewRequest(String datasourceId, String schema, String table,
                                     String timeColumn, String pkColumn,
                                     ArchiveTask.PkType pkType, int chunkSize,
                                     Integer retentionDays) {}

    /** 确认令牌请求。 */
    public record ConfirmTokenRequest(String action, String targetId) {}
}
