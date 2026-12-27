package xyz.apleax.ALogin.SQL.Migrate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 在既有 MySQL 实例上创建唯一临时库 {@code alogin_schema_it_<随机>}，用完 DROP。
 * 只操作自己创建的临时库，不触碰现有业务库/测试库。
 */
final class MysqlBackend implements DialectBackend {
    private static final String DB_PREFIX = "alogin_schema_it_";
    private static final String SCHEME = "jdbc:mysql://";

    private final String adminUrl;
    private final String user;
    private final String password;
    private final String database;
    private final String url;

    MysqlBackend(String adminUrl, String user, String password, String database) {
        if (!database.matches("[a-z0-9_]+") || !database.startsWith(DB_PREFIX)) {
            throw new IllegalArgumentException("拒绝操作非测试临时库: " + database);
        }
        this.adminUrl = adminUrl;
        this.user = user;
        this.password = password;
        this.database = database;
        this.url = withDatabase(adminUrl, database);
    }

    /**
     * 把 {@code jdbc:mysql://host:port[/旧库][?参数]} 的库名部分替换成临时库，保留原查询参数。
     */
    static String withDatabase(String adminUrl, String database) {
        int queryIndex = adminUrl.indexOf('?');
        String base = queryIndex >= 0 ? adminUrl.substring(0, queryIndex) : adminUrl;
        String query = queryIndex >= 0 ? adminUrl.substring(queryIndex) : "";
        if (!base.regionMatches(true, 0, SCHEME, 0, SCHEME.length())) {
            throw new IllegalArgumentException("MySQL ADMIN_URL 必须以 " + SCHEME + " 开头");
        }
        String rest = base.substring(SCHEME.length());
        int slash = rest.indexOf('/');
        String authority = slash >= 0 ? rest.substring(0, slash) : rest;
        return SCHEME + authority + "/" + database + query;
    }

    private Connection adminConnection() throws SQLException {
        return DriverManager.getConnection(adminUrl, user, password);
    }

    @Override
    public DatabaseDialect dialect() {
        return DatabaseDialect.MYSQL;
    }

    @Override
    public void provision() throws SQLException {
        try (Connection connection = adminConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
    }

    @Override
    public DataSource dataSource() {
        return new SimpleDataSource(url, user, password);
    }

    @Override
    public Connection openConnection() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    @Override
    public void dispose() {
        try (Connection connection = adminConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS `" + database + "`");
        } catch (SQLException e) {
            System.err.println("[WARN] 清理 MySQL 临时库 " + database + " 失败: " + e.getMessage());
        }
    }

    @Override
    public boolean acquireMigrationLock(Connection session, String lockName) throws SQLException {
        try (PreparedStatement statement = session.prepareStatement("SELECT GET_LOCK(?, 0)")) {
            statement.setString(1, lockName);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    @Override
    public void releaseMigrationLock(Connection session, String lockName) throws SQLException {
        try (PreparedStatement statement = session.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, lockName);
            try (ResultSet rs = statement.executeQuery()) {
                // consume
            }
        }
    }
}
