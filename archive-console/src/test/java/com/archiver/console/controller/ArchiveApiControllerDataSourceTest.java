package com.archiver.console.controller;

import com.archiver.console.ArchiveProperties;
import com.archiver.console.service.ArchiveService;
import com.archiver.core.model.DataSourceConfig;
import com.archiver.storage.sqlite.SecretKeyMismatchException;
import com.archiver.storage.sqlite.SqliteArchiveStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 数据源「测试连接 / 保存」的密码处理。
 *
 * <p>守住一条底线：<b>脱敏占位符 {@code ********} 永远不能被当成真实密码</b>。
 * 一旦把它发给数据库，用户看到的就只有误导性的
 * 「Access denied for user 'root'@'…' (using password: YES)」，
 * 真正的病因（本地密钥与元数据库不匹配、密码根本读不出来）会被完全掩盖。
 */
class ArchiveApiControllerDataSourceTest {

    private ArchiveService service;
    private ArchiveApiController controller;

    @BeforeEach
    void setUp() {
        service = mock(ArchiveService.class);
        controller = new ArchiveApiController(service, mock(SqliteArchiveStore.class),
                new ArchiveProperties());
    }

    private DataSourceConfig storedWithPassword(String password) {
        return DataSourceConfig.builder()
                .id("ds-1").name("ITMS").dbType("mysql")
                .jdbcUrl("jdbc:mysql://192.168.110.146:3306/itmsv2alarmforward")
                .username("root").password(password)
                .bizSchema("itmsv2alarmforward").coldSchema("arc_cold")
                .enabled(true).createdAt(Instant.now()).build();
    }

    private ArchiveApiController.DataSourceRequest req(String id, String password) {
        return new ArchiveApiController.DataSourceRequest(id, "ITMS", "mysql",
                "jdbc:mysql://192.168.110.146:3306/itmsv2alarmforward", "root", password,
                "itmsv2alarmforward", "arc_cold");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> inner(Map<String, Object> envelope) {
        return (Map<String, Object>) envelope.get("data");
    }

    @Test
    @DisplayName("D-01 占位符 + 无 id：直接拒绝，不发起连接")
    void maskWithoutIdRejectedBeforeConnect() {
        Map<String, Object> r = inner(controller.testDataSource(req(null, DataSourceConfig.MASK)));
        assertEquals(Boolean.FALSE, r.get("success"));
        assertTrue(((String) r.get("message")).contains("未提供密码"), "应说明缺少密码");
        verify(service, never()).testDataSource(any());
    }

    @Test
    @DisplayName("D-02 占位符 + id：用存储里的真实密码连接，绝不把占位符发出去")
    void maskReplacedByStoredPassword() {
        when(service.findDataSource("ds-1")).thenReturn(Optional.of(storedWithPassword("realPass")));
        when(service.testDataSource(any())).thenReturn(Map.of("success", true));

        Map<String, Object> r = inner(controller.testDataSource(req("ds-1", DataSourceConfig.MASK)));
        assertEquals(Boolean.TRUE, r.get("success"));

        ArgumentCaptor<DataSourceConfig> cap = ArgumentCaptor.forClass(DataSourceConfig.class);
        verify(service).testDataSource(cap.capture());
        assertEquals("realPass", cap.getValue().password(),
                "发往数据库的必须是真实密码，不能是脱敏占位符");
    }

    @Test
    @DisplayName("D-03 密钥不匹配：给出可操作的错误，且不发起连接")
    void keyMismatchGivesActionableError() {
        when(service.findDataSource("ds-1")).thenThrow(new SecretKeyMismatchException(
                "数据源密码解密失败：本地密钥与元数据库不匹配。处理方式：编辑该数据源，重新填写密码并保存。"));

        Map<String, Object> r = inner(controller.testDataSource(req("ds-1", DataSourceConfig.MASK)));
        assertEquals(Boolean.FALSE, r.get("success"));
        assertTrue(((String) r.get("message")).contains("解密失败"));
        assertTrue(((String) r.get("message")).contains("重新填写密码"), "应指明处置方式");
        verify(service, never()).testDataSource(any());
    }

    @Test
    @DisplayName("D-04 保存时传占位符：沿用存储中的旧密码，不把占位符写库")
    void saveKeepsStoredPassword() {
        when(service.findDataSource("ds-1")).thenReturn(Optional.of(storedWithPassword("realPass")));

        controller.saveDataSource(req("ds-1", DataSourceConfig.MASK));

        ArgumentCaptor<DataSourceConfig> cap = ArgumentCaptor.forClass(DataSourceConfig.class);
        verify(service).saveDataSource(cap.capture());
        assertEquals("realPass", cap.getValue().password());
    }

    @Test
    @DisplayName("D-05 保存时密钥不匹配：拒绝保存，不把密码静默清空")
    void saveFailsWhenKeyMismatch() {
        when(service.findDataSource("ds-1")).thenThrow(new SecretKeyMismatchException(
                "数据源密码解密失败：本地密钥与元数据库不匹配。处理方式：编辑该数据源，重新填写密码并保存。"));

        ResponseEntity<Map<String, Object>> resp = controller.saveDataSource(
                req("ds-1", DataSourceConfig.MASK));
        assertEquals(400, resp.getStatusCode().value());
        assertTrue(((String) resp.getBody().get("message")).contains("解密失败"));
        verify(service, never()).saveDataSource(any());
    }

    @Test
    @DisplayName("D-06 新建数据源时传占位符：按「未填密码」处理，不把占位符写库")
    void newDataSourceWithMaskTreatedAsBlank() {
        controller.saveDataSource(req(null, DataSourceConfig.MASK));

        ArgumentCaptor<DataSourceConfig> cap = ArgumentCaptor.forClass(DataSourceConfig.class);
        verify(service).saveDataSource(cap.capture());
        assertEquals(null, cap.getValue().password(), "占位符不能被当成真实密码写库");
    }
}
