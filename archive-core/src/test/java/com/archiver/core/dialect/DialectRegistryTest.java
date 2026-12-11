package com.archiver.core.dialect;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DialectRegistryTest {

    @Test
    @DisplayName("OceanBase Oracle 模式识别不受 URL 参数大小写影响")
    void oceanBaseOracleModeIsCaseInsensitive() {
        assertTrue(DialectRegistry.oceanBaseOracleMode("jdbc:oceanbase://h:2881/db?OB_USER_MODE=Oracle"));
        assertTrue(DialectRegistry.oceanBaseOracleMode("jdbc:oceanbase://h:2881/db?ob_user_mode=oracle"));
        assertTrue(DialectRegistry.oceanBaseOracleMode(
                "jdbc:oceanbase://h:2881/db?OB_USER_MODE=Oracle".toLowerCase()));
        assertFalse(DialectRegistry.oceanBaseOracleMode("jdbc:oceanbase://h:2881/db?ob_user_mode=mysql"));
        assertFalse(DialectRegistry.oceanBaseOracleMode(null));
    }
}
