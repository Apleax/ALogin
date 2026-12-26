package xyz.apleax.ALogin.SQL.Migrate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * 一个隔离的测试数据库（SQLite 临时文件 / MySQL 临时库 / SQL Server 临时库）。
 */
interface DialectBackend {
    DatabaseDialect dialect();

    /**
     * 创建隔离数据库；SQLite 无需创建。
     */
    void provision() throws SQLException;

    DataSource dataSource();

    Connection openConnection() throws SQLException;

    /**
     * 文件型后端（当前仅 SQLite）的 JDBC URL，供连接池用例使用；外部库后端返回 null。
     */
    default String jdbcUrl() {
        return null;
    }

    /**
     * 删除隔离数据库并吞掉清理异常（只打印到 stderr），不删除任何非本测试创建的库。
     */
    void dispose();

    /**
     * MySQL GET_LOCK / SQL Server sp_getapplock 是否可用；SQLite 使用 BEGIN IMMEDIATE，没有命名锁。
     */
    default boolean supportsNamedLock() {
        return dialect() != DatabaseDialect.SQLITE;
    }

    /**
     * 在独立会话上占用迁移锁（锁占用场景的准备步骤）。
     */
    default boolean acquireMigrationLock(Connection session, String lockName) throws SQLException {
        return false;
    }

    default void releaseMigrationLock(Connection session, String lockName) throws SQLException {
        // 仅 MySQL / SQL Server 支持
    }
}
