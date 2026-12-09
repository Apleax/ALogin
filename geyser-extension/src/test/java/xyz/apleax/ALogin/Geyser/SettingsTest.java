package xyz.apleax.ALogin.Geyser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 按角色加载配置: 模板生成、登录侧字段隔离、必填校验与字段解析
 *
 * @author Apleax
 */
class SettingsTest {
    @TempDir
    Path dataFolder;

    @Test
    void generatesLoginTemplateOnFirstStart() throws IOException {
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.LOGIN, logger));

        Path file = dataFolder.resolve(Settings.LOGIN_FILE_NAME);
        assertTrue(Files.exists(file));
        assertTrue(logger.infos().contains("Generated " + Settings.LOGIN_FILE_NAME + "; fill required fields and restart."));
        Properties properties = properties(Settings.LOGIN_FILE_NAME);
        for (String key : new String[]{"bedrock-address", "transfer-target", "form-login", "xuid-autologin",
                "alogin-url", "server-id", "cookie-key", "alogin-header-name", "alogin-header-value",
                "form-close-command", "bedrock-mark-command"}) {
            assertTrue(properties.containsKey(key), "missing key " + key);
        }
        assertTrue(properties.getProperty("bedrock-address").isEmpty());
        assertEquals("aloginclose", properties.getProperty("form-close-command"));
        assertEquals("aloginbedrock", properties.getProperty("bedrock-mark-command"));
    }

    @Test
    void generatesGameTemplateWithoutLoginOnlyKeys() throws IOException {
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.GAME, logger));

        Path file = dataFolder.resolve(Settings.GAME_FILE_NAME);
        assertTrue(Files.exists(file));
        Properties properties = properties(Settings.GAME_FILE_NAME);
        assertFalse(properties.containsKey("form-login"));
        assertFalse(properties.containsKey("xuid-autologin"));
        assertFalse(properties.containsKey("bedrock-address"));
        assertEquals("1500", properties.getProperty("consume-timeout-ms"));
        assertEquals("direct", properties.getProperty("game-mode"));
        assertTrue(properties.containsKey("server-id"));
        assertTrue(properties.containsKey("alogin-url"));
    }

    @Test
    void parsesValidLoginConfig() throws IOException {
        writeLogin("""
                bedrock-address=play.example.com:19132
                transfer-target=game.example.com:19133
                form-login=true
                xuid-autologin=true
                alogin-url=http://127.0.0.1:8080
                server-id=login-a
                cookie-key=alogin
                alogin-header-name=X-ALogin-Key
                alogin-header-value=secret
                form-close-command=/aloginclose
                bedrock-mark-command=/aloginbedrock
                """);

        Settings settings = Settings.load(dataFolder, Role.LOGIN, new TestExtensionLogger());

        assertNotNull(settings);
        assertEquals("play.example.com", settings.bedrockAddress().host());
        assertEquals(19132, settings.bedrockAddress().port());
        assertEquals("game.example.com", settings.transferTarget().host());
        assertEquals(19133, settings.transferTarget().port());
        assertTrue(settings.formLogin());
        assertTrue(settings.xuidAutologin());
        assertEquals("http://127.0.0.1:8080", settings.aloginUrl());
        assertEquals("login-a", settings.serverId());
        assertEquals("alogin", settings.cookieKey());
        assertEquals("X-ALogin-Key", settings.aloginHeader().name());
        assertEquals("secret", settings.aloginHeader().value());
        // 前导 '/' 被去掉: GeyserConnection#sendCommand 只接受裸命令
        assertEquals("aloginclose", settings.formCloseCommand());
        assertEquals("aloginbedrock", settings.bedrockMarkCommand());
        assertEquals(Settings.GameMode.DIRECT, settings.gameMode());
        assertEquals(1500L, settings.consumeTimeoutMillis());
    }

    @Test
    void emptyBedrockAddressIsRejectedEvenWithTransferTarget() throws IOException {
        writeLogin("""
                bedrock-address=
                transfer-target=game.example.com:19132
                xuid-autologin=true
                alogin-url=http://127.0.0.1:8080
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.LOGIN, logger));
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("'bedrock-address' is required")));
    }

    @Test
    void parsesValidGameConfig() throws IOException {
        writeGame("""
                server-id=game-a
                alogin-url=https://apleax.example
                cookie-key=alogin
                consume-timeout-ms=2500
                game-mode=self-transfer
                """);

        Settings settings = Settings.load(dataFolder, Role.GAME, new TestExtensionLogger());

        assertNotNull(settings);
        assertEquals("game-a", settings.serverId());
        assertEquals("https://apleax.example", settings.aloginUrl());
        assertEquals(2500L, settings.consumeTimeoutMillis());
        assertEquals(Settings.GameMode.SELF_TRANSFER, settings.gameMode());
        assertFalse(settings.formLogin());
        assertFalse(settings.xuidAutologin());
        assertNull(settings.bedrockAddress());
        assertNull(settings.transferTarget());
    }

    @Test
    void gameRejectsFormLogin() throws IOException {
        writeGame("""
                alogin-url=http://127.0.0.1:8080
                form-login=true
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.GAME, logger));
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("'form-login' is only valid")));
    }

    @Test
    void gameRejectsXuidAutologin() throws IOException {
        writeGame("""
                alogin-url=http://127.0.0.1:8080
                xuid-autologin=true
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.GAME, logger));
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("'xuid-autologin' is only valid")));
    }

    @Test
    void gameRejectsBedrockAddress() throws IOException {
        writeGame("""
                alogin-url=http://127.0.0.1:8080
                bedrock-address=play.example.com:19132
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.GAME, logger));
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("'bedrock-address' is only valid")));
    }

    @Test
    void loginRequiresBedrockAddress() throws IOException {
        writeLogin("""
                xuid-autologin=true
                alogin-url=http://127.0.0.1:8080
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.LOGIN, logger));
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("'bedrock-address' is required")));
    }

    @Test
    void loginRequiresAtLeastOneLoginMode() throws IOException {
        writeLogin("""
                bedrock-address=play.example.com:19132
                form-login=false
                xuid-autologin=false
                alogin-url=http://127.0.0.1:8080
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.LOGIN, logger));
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("At least one of")));
    }

    @Test
    void requiresAloginUrl() throws IOException {
        writeGame("""
                server-id=game-a
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.GAME, logger));
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("'alogin-url' is required")));
    }

    @Test
    void rejectsNonHttpAloginUrl() throws IOException {
        writeGame("""
                alogin-url=ftp://127.0.0.1:8080
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.GAME, logger));
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("invalid 'alogin-url'")));
    }

    @Test
    void rejectsInvalidServerId() throws IOException {
        writeGame("""
                alogin-url=http://127.0.0.1:8080
                server-id=带中文
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        assertNull(Settings.load(dataFolder, Role.GAME, logger));
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("invalid 'server-id'")));
    }

    @Test
    void fallsBackToDefaultCookieKey() throws IOException {
        writeGame("""
                alogin-url=http://127.0.0.1:8080
                cookie-key=bad key
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        Settings settings = Settings.load(dataFolder, Role.GAME, logger);

        assertNotNull(settings);
        assertEquals("alogin", settings.cookieKey());
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("invalid 'cookie-key'")));
    }

    @Test
    void headerNeedsBothNameAndValue() throws IOException {
        writeGame("""
                alogin-url=http://127.0.0.1:8080
                alogin-header-name=X-ALogin-Key
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        Settings settings = Settings.load(dataFolder, Role.GAME, logger);

        assertNotNull(settings);
        assertNull(settings.aloginHeader());
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("must be set together")));
    }

    @Test
    void invalidGameModeFallsBackToDirect() throws IOException {
        writeGame("""
                alogin-url=http://127.0.0.1:8080
                game-mode=proxy
                """);
        TestExtensionLogger logger = new TestExtensionLogger();

        Settings settings = Settings.load(dataFolder, Role.GAME, logger);

        assertNotNull(settings);
        assertEquals(Settings.GameMode.DIRECT, settings.gameMode());
        assertTrue(logger.errors().stream().anyMatch(message -> message.contains("invalid 'game-mode'")));
    }

    private void writeLogin(String content) throws IOException {
        Files.writeString(dataFolder.resolve(Settings.LOGIN_FILE_NAME), content, StandardCharsets.UTF_8);
    }

    private void writeGame(String content) throws IOException {
        Files.writeString(dataFolder.resolve(Settings.GAME_FILE_NAME), content, StandardCharsets.UTF_8);
    }

    private Properties properties(String fileName) throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(dataFolder.resolve(fileName), StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return properties;
    }
}
