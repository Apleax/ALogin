package xyz.apleax.ALogin.SQL.Migrate;

import java.util.Locale;
import java.util.UUID;

/**
 * 外部数据库集成测试的环境变量入口。测试代码与输出均不包含口令，口令只从环境变量读取。
 * <ul>
 *     <li>MySQL：{@code ALOGIN_IT_MYSQL_ADMIN_URL} / {@code ALOGIN_IT_MYSQL_USER} / {@code ALOGIN_IT_MYSQL_PASSWORD}</li>
 *     <li>SQL Server：{@code ALOGIN_IT_MSSQL_ADMIN_URL} / {@code ALOGIN_IT_MSSQL_USER} / {@code ALOGIN_IT_MSSQL_PASSWORD}</li>
 * </ul>
 * ADMIN_URL 必须带足以建库/删库的管理账号；测试只会创建并删除 {@code alogin_schema_it_<随机>} 临时库。
 */
final class ItEnvironment {
    static final String MYSQL_URL = "ALOGIN_IT_MYSQL_ADMIN_URL";
    static final String MYSQL_USER = "ALOGIN_IT_MYSQL_USER";
    static final String MYSQL_PASSWORD = "ALOGIN_IT_MYSQL_PASSWORD";
    static final String MSSQL_URL = "ALOGIN_IT_MSSQL_ADMIN_URL";
    static final String MSSQL_USER = "ALOGIN_IT_MSSQL_USER";
    static final String MSSQL_PASSWORD = "ALOGIN_IT_MSSQL_PASSWORD";

    private ItEnvironment() {
    }

    static boolean mysqlConfigured() {
        return configured(MYSQL_URL, MYSQL_USER, MYSQL_PASSWORD);
    }

    static boolean mssqlConfigured() {
        return configured(MSSQL_URL, MSSQL_USER, MSSQL_PASSWORD);
    }

    private static boolean configured(String... names) {
        for (String name : names) {
            String value = System.getenv(name);
            if (value == null || value.isBlank()) return false;
        }
        return true;
    }

    static String mysqlUrl() {
        return required(MYSQL_URL);
    }

    static String mysqlUser() {
        return required(MYSQL_USER);
    }

    static String mysqlPassword() {
        return required(MYSQL_PASSWORD);
    }

    static String mssqlUrl() {
        return required(MSSQL_URL);
    }

    static String mssqlUser() {
        return required(MSSQL_USER);
    }

    static String mssqlPassword() {
        return required(MSSQL_PASSWORD);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("缺少环境变量 " + name);
        return value;
    }

    static String uniqueDatabaseName() {
        String random = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toLowerCase(Locale.ROOT);
        return "alogin_schema_it_" + random;
    }
}
