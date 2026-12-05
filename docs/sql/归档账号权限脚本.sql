-- =====================================================================
-- 归档账号权限脚本
-- ---------------------------------------------------------------------
-- 原则：**只给业务表的 SELECT 与 DELETE，冷端对象由 DBA 预建**。
-- 归档服务对业务库不做任何 DDL，不加列、不加索引、不动分区。
--
-- 变量：BIZ=业务 schema，ARC_COLD=冷端 schema，ARCHIVER=归档账号
-- 按目标库类型选择对应段落执行。
-- =====================================================================


-- =====================================================================
-- 达梦 DM8
-- =====================================================================
-- 业务侧（只读 + 可删，不给 DDL）
-- GRANT SELECT, DELETE ON BIZ.T_ORDER TO ARCHIVER;
--
-- 冷侧（对象已由 DBA 预建）
-- GRANT SELECT, INSERT, UPDATE ON ARC_COLD.T_ORDER TO ARCHIVER;
--
-- 若冷端对象由服务自动创建，则改为：
-- GRANT CREATE SESSION, CREATE TABLE, CREATE INDEX TO ARCHIVER;


-- =====================================================================
-- 人大金仓 KingbaseES V9
-- =====================================================================
-- GRANT SELECT, DELETE ON BIZ.T_ORDER TO ARCHIVER;
-- GRANT USAGE ON SCHEMA ARC_COLD TO ARCHIVER;
-- GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA ARC_COLD TO ARCHIVER;


-- =====================================================================
-- OceanBase（MySQL 模式）
-- =====================================================================
-- GRANT SELECT, DELETE ON BIZ.T_ORDER TO 'ARCHIVER'@'%';
-- GRANT SELECT, INSERT, UPDATE ON ARC_COLD.* TO 'ARCHIVER'@'%';


-- =====================================================================
-- MySQL 8
-- =====================================================================
-- GRANT SELECT, DELETE ON BIZ.T_ORDER TO 'ARCHIVER'@'%';
-- GRANT SELECT, INSERT, UPDATE ON ARC_COLD.* TO 'ARCHIVER'@'%';


-- =====================================================================
-- PostgreSQL
-- =====================================================================
-- GRANT SELECT, DELETE ON BIZ.T_ORDER TO ARCHIVER;
-- GRANT USAGE ON SCHEMA arc_cold TO ARCHIVER;
-- GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA arc_cold TO ARCHIVER;


-- =====================================================================
-- 权限自检
-- ---------------------------------------------------------------------
-- 归档账号**不应**拥有以下权限（出现即为配置错误）：
--   · 业务表的 ALTER / CREATE INDEX / INSERT / UPDATE
--   · 业务库中任意 CREATE（建表/建 schema）
--   · DBA、SYSDBA 等管理角色
--
-- MySQL 自检：
--   SHOW GRANTS FOR 'ARCHIVER'@'%';
--
-- PostgreSQL 自检：
--   SELECT * FROM information_schema.role_table_grants
--    WHERE grantee = 'archiver';
--
-- 达梦自检：
--   SELECT * FROM DBA_SYS_PRIVS WHERE GRANTEE = 'ARCHIVER';
