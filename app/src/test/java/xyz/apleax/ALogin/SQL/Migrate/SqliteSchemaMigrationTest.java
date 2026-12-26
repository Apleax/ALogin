package xyz.apleax.ALogin.SQL.Migrate;

import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/**
 * SQLite 方言集成测试：每个用例使用 @TempDir 下独立的临时数据库文件，默认 mvn test 必跑。
 */
class SqliteSchemaMigrationTest extends SchemaMigrationContract {
    @TempDir
    Path tempDir;

    private int sequence;

    @Override
    protected DialectBackend createBackend() {
        return new SqliteBackend(tempDir, "schema-it-" + (++sequence) + ".db");
    }

    @Override
    protected boolean namedLockSupported() {
        return false;
    }

    @Override
    protected boolean sqliteWriteLockSupported() {
        return true;
    }
}
