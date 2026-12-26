package xyz.apleax.ALogin.SQL.Migrate;

/**
 * 支持启动建表与版本化迁移的数据库方言。
 *
 * @author Apleax
 */
public enum DatabaseDialect {
    MYSQL("mysql"),
    SQLSERVER("sqlserver"),
    SQLITE("sqlite");

    private final String key;

    DatabaseDialect(String key) {
        this.key = key;
    }

    /**
     * 与 {@code DataBase.choose} 及 {@code SQL/<choose>/} 目录名一致的方言标识
     */
    public String key() {
        return key;
    }

    public static DatabaseDialect fromKey(String key) {
        if (key == null) throw new IllegalArgumentException("数据库类型为空");
        for (DatabaseDialect dialect : values()) {
            if (dialect.key.equalsIgnoreCase(key)) return dialect;
        }
        throw new IllegalArgumentException("不支持自动建表与迁移的数据库类型: " + key);
    }
}
