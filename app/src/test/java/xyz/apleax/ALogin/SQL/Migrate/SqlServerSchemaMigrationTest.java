package xyz.apleax.ALogin.SQL.Migrate;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;

import java.sql.SQLException;

/**
 * SQL Server 方言集成测试。环境变量未设置时每个用例由 JUnit Assumptions 跳过（默认 mvn -o test 保持绿）；
 * 启用后每个用例创建并最终删除独立的 {@code alogin_schema_it_<随机>} 临时库，不触碰 ALogin 等现有库。
 */
class SqlServerSchemaMigrationTest extends SchemaMigrationContract {
    @BeforeEach
    void requireEnvironment() {
        Assumptions.assumeTrue(ItEnvironment.mssqlConfigured(),
                "SQL Server 集成测试跳过：未设置 ALOGIN_IT_MSSQL_ADMIN_URL / ALOGIN_IT_MSSQL_USER / ALOGIN_IT_MSSQL_PASSWORD");
    }

    @Override
    protected DialectBackend createBackend() throws SQLException {
        return new SqlServerBackend(ItEnvironment.mssqlUrl(), ItEnvironment.mssqlUser(), ItEnvironment.mssqlPassword(),
                ItEnvironment.uniqueDatabaseName());
    }
}
