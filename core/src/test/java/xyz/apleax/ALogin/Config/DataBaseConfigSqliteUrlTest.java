package xyz.apleax.ALogin.Config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SQLite 默认 URL 拼接与目录准备：jdbc:sqlite:<path>（不能多 //），默认路径下 DataBase 目录自动创建。
 */
class DataBaseConfigSqliteUrlTest {
    @TempDir
    Path tempDir;

    @Test
    void explicitPathUrlUsesSingleColonFormAndCreatesParentDirectory() throws Exception {
        Path dbFile = tempDir.resolve("nested").resolve("dir").resolve("alogin.db");
        String url = DataBaseConfig.sqliteJdbcUrl(dbFile.toString());

        assertEquals("jdbc:sqlite:" + dbFile, url);
        assertTrue(Files.isDirectory(dbFile.getParent()), "SQLite 库文件父目录应被自动创建");
        try (Connection connection = DriverManager.getConnection(url)) {
            assertTrue(connection.isValid(2));
        }
        assertTrue(Files.isRegularFile(dbFile));
    }

    @Test
    void defaultPathCreatesDataBaseDirectoryUnderWorkingDirectory() throws Exception {
        String original = System.getProperty("user.dir");
        try {
            System.setProperty("user.dir", tempDir.toString());
            String url = DataBaseConfig.sqliteJdbcUrl(null);

            Path expectedFile = tempDir.resolve("DataBase").resolve("ALogin.db");
            assertEquals("jdbc:sqlite:" + expectedFile, url);
            assertTrue(Files.isDirectory(expectedFile.getParent()), "默认 DataBase 目录应被自动创建");
            try (Connection connection = DriverManager.getConnection(url)) {
                assertTrue(connection.isValid(2));
            }
            assertTrue(Files.isRegularFile(expectedFile));
        } finally {
            System.setProperty("user.dir", original);
        }
    }

    @Test
    void memoryPathIsNotTreatedAsFile() {
        assertEquals("jdbc:sqlite::memory:", DataBaseConfig.sqliteJdbcUrl(":memory:"));
    }
}
