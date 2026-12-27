package xyz.apleax.ALogin.SQL.Migrate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 在既有 SQL Server 实例上创建唯一临时库 {@code alogin_schema_it_<随机>}，用完切回 master 删除。
 * 只操作自己创建的临时库，绝不触碰 ALogin 或 alogin_test* 等现有库。
 */
final class SqlServerBackend implements DialectBackend {
    private static final String DB_PREFIX = "alogin_schema_it_";
    private static final Pattern DATABASE_NAME = Pattern.compile("(?i)(^|;)databaseName=[^;]*");

    private final String adminUrl;
    private final String user;
    private final String password;
    private final String database;
    private final String url;

    SqlServerBackend(String adminUrl, String user, String password, String database) {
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
     * 把 JDBC URL 里的 databaseName 换成临时库（没有该属性则追加），其余属性（encrypt 等）原样保留。
     */
    static String withDatabase(String adminUrl, String database) {
        Matcher matcher = DATABASE_NAME.matcher(adminUrl);
        if (matcher.find()) {
            return matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + "databaseName=" + database));
        }
        String separator = adminUrl.endsWith(";") ? "" : ";";
        return adminUrl + separator + "databaseName=" + database;
    }

    private Connection adminConnection() throws SQLException {
        return DriverManager.getConnection(adminUrl, user, password);
    }

    @Override
    public DatabaseDialect dialect() {
        return DatabaseDialect.SQLSERVER;
    }

    @Override
    public void provision() throws SQLException {
        try (Connection connection = adminConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE [" + database + "]");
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
            boolean exists;
            try (ResultSet rs = statement.executeQuery("SELECT CASE WHEN DB_ID(N'" + database + "') IS NULL THEN 0 ELSE 1 END")) {
                exists = rs.next() && rs.getInt(1) == 1;
            }
            if (!exists) return;
            statement.execute("ALTER DATABASE [" + database + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE");
            statement.execute("DROP DATABASE [" + database + "]");
        } catch (SQLException e) {
            System.err.println("[WARN] 清理 SQL Server 临时库 " + database + " 失败: " + e.getMessage());
        }
    }

    @Override
    public boolean acquireMigrationLock(Connection session, String lockName) throws SQLException {
        String sql = "DECLARE @res INT; EXEC @res = sp_getapplock @Resource = N'" + escape(lockName)
                + "', @LockMode = 'Exclusive', @LockOwner = 'Session', @LockTimeout = 0; SELECT @res AS lock_result;";
        try (Statement statement = session.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() && rs.getInt(1) >= 0;
        }
    }

    @Override
    public void releaseMigrationLock(Connection session, String lockName) throws SQLException {
        try (Statement statement = session.createStatement()) {
            statement.execute("EXEC sp_releaseapplock @Resource = N'" + escape(lockName) + "', @LockOwner = 'Session'");
        }
    }

    private static String escape(String literal) {
        return literal.replace("'", "''");
    }
}
