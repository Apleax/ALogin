package xyz.apleax.ALogin.Geyser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * role.txt 引导: 首启生成模板、非法值拒绝、login/game 解析
 *
 * @author Apleax
 */
class RoleBootstrapTest {
    @TempDir
    Path dataFolder;

    @Test
    void generatesTemplateOnFirstStart() throws IOException {
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(RoleBootstrap.load(dataFolder, logger));

        Path file = dataFolder.resolve("role.txt");
        assertTrue(Files.exists(file));
        String content = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(content.contains("role="));
        assertTrue(content.contains("类似 eula.txt"));
        assertTrue(logger.infos().contains("Generated role.txt; set role=login|game and restart Geyser."));
        assertTrue(logger.errors().isEmpty());
    }

    @Test
    void parsesLoginRole() throws IOException {
        write("role=login");

        assertEquals(Role.LOGIN, RoleBootstrap.load(dataFolder, new TestExtensionLogger()));
    }

    @Test
    void parsesGameRoleIgnoringCaseAndSpaces() throws IOException {
        write("""
                # 注释行
                role = GAME
                """);

        assertEquals(Role.GAME, RoleBootstrap.load(dataFolder, new TestExtensionLogger()));
    }

    @Test
    void rejectsUnknownRole() throws IOException {
        write("role=proxy");
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(RoleBootstrap.load(dataFolder, logger));
        assertEquals(1, logger.errors().size());
        assertTrue(logger.errors().getFirst().contains("Invalid role 'proxy'"));
    }

    @Test
    void rejectsMissingRoleValue() throws IOException {
        write("""
                # ALogin Geyser 扩展引导文件（类似 eula.txt）
                role=
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(RoleBootstrap.load(dataFolder, logger));
        assertFalse(logger.errors().isEmpty());
    }

    @Test
    void rejectsRoleFileWithoutKey() throws IOException {
        write("""
                # 只有注释
                login
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(RoleBootstrap.load(dataFolder, logger));
        assertFalse(logger.errors().isEmpty());
    }

    @Test
    void roleFromRejectsNullAndBlank() {
        assertNull(Role.from(null));
        assertNull(Role.from("   "));
        assertNull(Role.from("login-server"));
        assertEquals(Role.LOGIN, Role.from(" Login "));
        assertEquals(Role.GAME, Role.from("game"));
    }

    private void write(String content) throws IOException {
        Files.writeString(dataFolder.resolve("role.txt"), content, StandardCharsets.UTF_8);
    }
}
