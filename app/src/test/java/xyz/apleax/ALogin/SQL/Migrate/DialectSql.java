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

    /**
     * 建一张列、主键、CHECK 都正确但缺少指向 account 外键的 account_two_factor，用于制造 v5 缺外键的半应用状态。
     */
    static void createAccountTwoFactorWithoutForeignKey(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "CREATE TABLE account_two_factor ("
                    + "account varchar(8) NOT NULL, "
                    + "credential_id varchar(36) NOT NULL, "
                    + "secret_ciphertext varbinary(256) NOT NULL, "
                    + "key_version int NOT NULL, "
                    + "last_used_step bigint DEFAULT NULL, "
                    + "created_at bigint NOT NULL, "
                    + "updated_at bigint NOT NULL, "
                    + "PRIMARY KEY (account), "
                    + "CONSTRAINT ck_account_two_factor_key_version CHECK (key_version > 0)"
                    + ") ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci";
            case SQLSERVER -> "CREATE TABLE account_two_factor ("
                    + "account NVARCHAR(8) NOT NULL, "
                    + "credential_id NVARCHAR(36) NOT NULL, "
                    + "secret_ciphertext VARBINARY(256) NOT NULL, "
                    + "key_version INT NOT NULL, "
                    + "last_used_step BIGINT NULL, "
                    + "created_at BIGINT NOT NULL, "
                    + "updated_at BIGINT NOT NULL, "
                    + "CONSTRAINT pk_account_two_factor PRIMARY KEY (account), "
                    + "CONSTRAINT ck_account_two_factor_key_version CHECK (key_version > 0))";
            case SQLITE -> "CREATE TABLE account_two_factor ("
                    + "account TEXT NOT NULL, "
                    + "credential_id TEXT NOT NULL, "
                    + "secret_ciphertext BLOB NOT NULL, "
                    + "key_version INTEGER NOT NULL, "
                    + "last_used_step INTEGER NULL, "
                    + "created_at INTEGER NOT NULL, "
                    + "updated_at INTEGER NOT NULL, "
                    + "CONSTRAINT pk_account_two_factor PRIMARY KEY (account), "
                    + "CONSTRAINT ck_account_two_factor_key_version CHECK (key_version > 0))";
        };
        execute(connection, sql);
    }

    /**
     * 建一张列、CHECK、外键都正确但缺少主键的 two_factor_enrollment，用于制造 v5 缺主键的半应用状态。
     * MySQL 会为外键列自动建索引，但不会生成 PRIMARY KEY；SQL Server / SQLite 同理。
     */
    static void createTwoFactorEnrollmentWithoutPrimaryKey(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "CREATE TABLE two_factor_enrollment ("
                    + "account varchar(8) NOT NULL, "
                    + "credential_id varchar(36) NOT NULL, "
                    + "secret_ciphertext varbinary(256) NOT NULL, "
                    + "key_version int NOT NULL, "
                    + "expires_at bigint NOT NULL, "
                    + "created_at bigint NOT NULL, "
                    + "CONSTRAINT ck_two_factor_enrollment_key_version CHECK (key_version > 0), "
                    + "CONSTRAINT fk_two_factor_enrollment_account FOREIGN KEY (account) REFERENCES account (account) "
                    + "ON DELETE CASCADE ON UPDATE CASCADE"
                    + ") ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci";
            case SQLSERVER -> "CREATE TABLE two_factor_enrollment ("
                    + "account NVARCHAR(8) NOT NULL, "
                    + "credential_id NVARCHAR(36) NOT NULL, "
                    + "secret_ciphertext VARBINARY(256) NOT NULL, "
                    + "key_version INT NOT NULL, "
                    + "expires_at BIGINT NOT NULL, "
                    + "created_at BIGINT NOT NULL, "
                    + "CONSTRAINT ck_two_factor_enrollment_key_version CHECK (key_version > 0), "
                    + "CONSTRAINT fk_two_factor_enrollment_account FOREIGN KEY (account) REFERENCES account (account) "
                    + "ON DELETE CASCADE ON UPDATE CASCADE)";
            case SQLITE -> "CREATE TABLE two_factor_enrollment ("
                    + "account TEXT NOT NULL, "
                    + "credential_id TEXT NOT NULL, "
                    + "secret_ciphertext BLOB NOT NULL, "
                    + "key_version INTEGER NOT NULL, "
                    + "expires_at INTEGER NOT NULL, "
                    + "created_at INTEGER NOT NULL, "
                    + "CONSTRAINT ck_two_factor_enrollment_key_version CHECK (key_version > 0), "
                    + "CONSTRAINT fk_two_factor_enrollment_account FOREIGN KEY (account) REFERENCES account (account) "
                    + "ON DELETE CASCADE ON UPDATE CASCADE)";
        };
        execute(connection, sql);
    }

    /**
     * 给最新结构的 two_factor_enrollment 追加一列，用于验证 v5 对“多余列”的拒绝（其余列与约束保持正确）。
     */
    static void addUnexpectedColumnToEnrollment(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "ALTER TABLE two_factor_enrollment ADD COLUMN unexpected_note varchar(16) DEFAULT NULL";
            case SQLSERVER -> "ALTER TABLE two_factor_enrollment ADD unexpected_note NVARCHAR(16) NULL";
            case SQLITE -> "ALTER TABLE two_factor_enrollment ADD COLUMN unexpected_note TEXT NULL";
        };
        execute(connection, sql);
    }

    /**
     * 模拟 v6 的 ALTER 已执行、但 data_version 尚未写成 6 的半完成状态：给旧 v5 的 account_two_factor 追加 enabled。
     * 与 DatabaseSchemaManager.alterAccountTwoFactorAddEnabledSql 的方言语句一致，已有行取默认 1。
     */
    static void addEnabledColumnToAccountTwoFactor(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "ALTER TABLE `account_two_factor` ADD COLUMN `enabled` tinyint(1) NOT NULL DEFAULT 1 COMMENT '是否启用 TOTP 强制验证：1=启用（密码登录必须通过 TOTP），0=停用（保留绑定凭据，密码登录不强制）' AFTER `updated_at`, ADD CONSTRAINT `ck_account_two_factor_enabled` CHECK (`enabled` IN (0, 1))";
            case SQLSERVER -> "ALTER TABLE account_two_factor ADD enabled BIT NOT NULL CONSTRAINT df_account_two_factor_enabled DEFAULT 1 CONSTRAINT ck_account_two_factor_enabled CHECK (enabled IN (0, 1))";
            case SQLITE -> "ALTER TABLE account_two_factor ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1))";
        };
        execute(connection, sql);
    }

    /**
     * 守护触发器：对 account_two_factor 执行 UPDATE/DELETE 直接报错。
     * 用于证明 v6 在 enabled 已存在（半完成/重放）时只做目录校验，不改写任何行（包括已停用的 enabled=false 行）。
     */
    static void createAccountTwoFactorWriteGuard(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "CREATE TRIGGER trg_it_two_factor_guard BEFORE UPDATE ON account_two_factor FOR EACH ROW "
                    + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'account_two_factor must not be updated by v6 replay'";
            case SQLSERVER -> "CREATE TRIGGER trg_it_two_factor_guard ON account_two_factor AFTER UPDATE, DELETE AS "
                    + "BEGIN THROW 50003, 'account_two_factor must not be rewritten by v6 replay', 1; END";
            case SQLITE -> "CREATE TRIGGER trg_it_two_factor_guard BEFORE UPDATE ON account_two_factor BEGIN "
                    + "SELECT RAISE(ABORT, 'account_two_factor must not be updated by v6 replay'); END";
        };
        execute(connection, sql);
    }

    /**
     * 修复用：给被测试删掉 updated_at 的 account_two_factor 补回该列（带默认 0 让已有行可加列）。
     */
    static void addUpdatedAtToAccountTwoFactor(Connection connection, DatabaseDialect dialect) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> "ALTER TABLE account_two_factor ADD COLUMN updated_at bigint NOT NULL DEFAULT 0";
            case SQLSERVER -> "ALTER TABLE account_two_factor ADD updated_at BIGINT NOT NULL CONSTRAINT df_it_atf_updated_at DEFAULT 0";
            case SQLITE -> "ALTER TABLE account_two_factor ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0";
        };
        execute(connection, sql);
    }

    static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
