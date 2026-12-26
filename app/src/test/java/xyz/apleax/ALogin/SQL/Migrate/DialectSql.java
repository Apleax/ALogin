package xyz.apleax.ALogin.SQL.Migrate;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 恢复/失败/只读守护用例专用的方言 DDL：模拟 DBA 手工预建、加列、修复缺列，以及"禁止改写"守护触发器。
 */
final class DialectSql {
    private DialectSql() {
    }

    /**
     * 建一张缺少 {@code updated_at} 列的 account_login_state，用于制造 v3 结构冲突（其他列名/类型按方言正确）。
     */
    static void createLoginStateWithoutUpdatedAt(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "CREATE TABLE account_login_state ("
                    + "account varchar(8) NOT NULL, "
                    + "last_login_ip varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL, "
                    + "last_login_time bigint DEFAULT NULL, "
                    + "PRIMARY KEY (account), "
                    + "CONSTRAINT fk_account_login_state_account FOREIGN KEY (account) REFERENCES account (account) "
                    + "ON DELETE CASCADE ON UPDATE CASCADE"
                    + ") ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci";
            case SQLSERVER -> "CREATE TABLE account_login_state ("
                    + "account NVARCHAR(8) NOT NULL, "
                    + "last_login_ip NVARCHAR(100) NULL, "
                    + "last_login_time BIGINT NULL, "
                    + "CONSTRAINT pk_account_login_state PRIMARY KEY (account), "
                    + "CONSTRAINT fk_account_login_state_account FOREIGN KEY (account) REFERENCES account (account) "
                    + "ON DELETE CASCADE ON UPDATE CASCADE)";
            case SQLITE -> "CREATE TABLE account_login_state ("
                    + "account TEXT NOT NULL, "
                    + "last_login_ip TEXT NULL, "
                    + "last_login_time INTEGER NULL, "
                    + "CONSTRAINT pk_account_login_state PRIMARY KEY (account), "
                    + "CONSTRAINT fk_account_login_state_account FOREIGN KEY (account) REFERENCES account (account) "
                    + "ON DELETE CASCADE ON UPDATE CASCADE)";
        };
        execute(connection, sql);
    }

    /**
     * 修复上面人为制造的缺列（updated_at 带默认 0，使 ALTER 可落到已有行）。
     */
    static void addUpdatedAtToLoginState(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "ALTER TABLE account_login_state ADD COLUMN updated_at bigint NOT NULL DEFAULT 0";
            case SQLSERVER -> "ALTER TABLE account_login_state ADD updated_at BIGINT NOT NULL CONSTRAINT df_it_als_updated_at DEFAULT 0";
            case SQLITE -> "ALTER TABLE account_login_state ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0";
        };
        execute(connection, sql);
    }

    /**
     * 模拟 DBA 在版本号尚未写入前，手工给 skin 加上可空的 properties 列（尚未回填）。
     */
    static void addSkinPropertiesColumn(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "ALTER TABLE skin ADD COLUMN properties varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL";
            case SQLSERVER -> "ALTER TABLE skin ADD properties NVARCHAR(2000) NULL";
            case SQLITE -> "ALTER TABLE skin ADD COLUMN properties TEXT NULL";
        };
        execute(connection, sql);
    }

    /**
     * 守护触发器：一旦对 account_login_state 执行 UPDATE/DELETE 就直接报错。只补版本、不重写数据的恢复流程应能绕过它。
     */
    static void createLoginStateWriteGuard(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "CREATE TRIGGER trg_it_login_state_guard BEFORE UPDATE ON account_login_state FOR EACH ROW "
                    + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'account_login_state must not be updated by version-only recovery'";
            case SQLSERVER -> "CREATE TRIGGER trg_it_login_state_guard ON account_login_state AFTER UPDATE, DELETE AS "
                    + "BEGIN THROW 50001, 'account_login_state must not be rewritten by version-only recovery', 1; END";
            case SQLITE -> "CREATE TRIGGER trg_it_login_state_guard BEFORE UPDATE ON account_login_state BEGIN "
                    + "SELECT RAISE(ABORT, 'account_login_state must not be updated by version-only recovery'); END";
        };
        execute(connection, sql);
    }

    /**
     * 守护触发器：一旦对 skin 执行 UPDATE/DELETE 就直接报错。回填已完成、只补 v4 版本号的恢复流程不应触发它。
     */
    static void createSkinWriteGuard(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "CREATE TRIGGER trg_it_skin_guard BEFORE UPDATE ON skin FOR EACH ROW "
                    + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'skin must not be updated by version-only recovery'";
            case SQLSERVER -> "CREATE TRIGGER trg_it_skin_guard ON skin AFTER UPDATE, DELETE AS "
                    + "BEGIN THROW 50002, 'skin must not be rewritten by version-only recovery', 1; END";
            case SQLITE -> "CREATE TRIGGER trg_it_skin_guard BEFORE UPDATE ON skin BEGIN "
                    + "SELECT RAISE(ABORT, 'skin must not be updated by version-only recovery'); END";
        };
        execute(connection, sql);
    }

    static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
