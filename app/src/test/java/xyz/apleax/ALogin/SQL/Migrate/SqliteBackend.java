package xyz.apleax.ALogin.SQL.Migrate;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * 每个实例对应 {@code @TempDir} 下的一个独立 SQLite 文件数据库。
 */
final class SqliteBackend implements DialectBackend {
    private final String url;

    SqliteBackend(Path directory, String fileName) {
        this.url = "jdbc:sqlite:" + directory.resolve(fileName).toAbsolutePath();
    }

    @Override
    public DatabaseDialect dialect() {
        return DatabaseDialect.SQLITE;
    }

    @Override
    public void provision() {
        // JUnit @TempDir 负责创建/清理目录
    }

    @Override
    public DataSource dataSource() {
        return new SimpleDataSource(url, null, null);
    }

    @Override
    public Connection openConnection() throws SQLException {
        return DriverManager.getConnection(url);
    }

    @Override
    public String jdbcUrl() {
        return url;
    }

    @Override
    public void dispose() {
        // 临时文件由 JUnit @TempDir 清理
    }

    @Override
    public boolean supportsNamedLock() {
        return false;
    }
}
