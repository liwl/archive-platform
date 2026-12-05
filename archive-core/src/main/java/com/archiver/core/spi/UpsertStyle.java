package com.archiver.core.spi;

/** UPSERT 风格。 */
public enum UpsertStyle {
    /** Oracle 族：MERGE INTO。 */
    MERGE,
    /** Oracle 族受限时的两步法：UPDATE + INSERT WHERE NOT EXISTS。 */
    TWO_STEP,
    /** PostgreSQL 族：ON CONFLICT DO UPDATE。 */
    ON_CONFLICT,
    /** MySQL 族：ON DUPLICATE KEY UPDATE。 */
    ON_DUPLICATE_KEY,
    /** 纯 INSERT，冲突即失败（用于校验）。 */
    PLAIN_INSERT
}
