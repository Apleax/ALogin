package xyz.apleax.ALogin.Command;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minestom.server.command.CommandManager;
import net.minestom.server.command.ConsoleSender;
import net.minestom.server.command.builder.CommandResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.testsupport.SolonTestSupport;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 真实 LoginCommand 的语法注册：/l 只剩邮箱+密码路径，验证码 literal 已被移除。
 * 动态码输入改走独立的 /code（见 {@link CodeCommandTest}）。
 */
class LoginCommandSyntaxTest {
    private LoginCommand loginCommand;
    private CommandManager manager;
    private RecordingConsoleSender console;

    @BeforeAll
    static void startSolon() {
        SolonTestSupport.start();
    }

    @AfterAll
    static void stopSolon() {
        SolonTestSupport.stop();
    }

    @BeforeEach
    void setUp() {
        loginCommand = new LoginCommand(null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        manager = new CommandManager();
        manager.register(loginCommand);
        console = new RecordingConsoleSender();
    }

    @AfterEach
    void tearDown() {
        loginCommand.stop();
    }

    @Test
    void onlyEmailPasswordSyntaxIsRegistered() {
        assertEquals(1, loginCommand.getSyntaxes().size(), "/l 只应保留一条 GreedyCredentials 语法");
        assertFalse(loginCommand.getSyntaxesStrings().stream().anyMatch(syntax -> syntax.contains("code")),
                "不应再注册 code literal 或 code 参数");
    }

    @Test
    void oldCodeCommandIsParsedAsMalformedEmail() {
        CommandResult result = manager.execute(console, "l code 123456");

        assertEquals(CommandResult.Type.SUCCESS, result.getType());
        assertEquals(List.of("邮箱格式错误"), console.messages(),
                "/l code 123456 现在走邮箱密码路径，邮箱 'code' 格式错误，不再进入 TOTP 处理");
    }

    @Test
    void codeWordFollowedByArbitraryTextIsStillOnlyEmailPasswordPath() {
        manager.execute(console, "l code xxx");
        assertEquals(List.of("邮箱格式错误"), console.messages());
    }

    @Test
    void emailStartingWithCodeStillMatchesGreedyCredentialsSyntax() {
        CommandResult result = manager.execute(console, "l code@example.com password");

        assertEquals(CommandResult.Type.SUCCESS, result.getType());
        // 非玩家在邮箱格式校验通过后按原有逻辑静默返回，不会被当作验证码指令
        assertEquals(List.of(), console.messages());
    }

    private static final class RecordingConsoleSender extends ConsoleSender {
        private final List<String> messages = new ArrayList<>();

        @Override
        public void sendMessage(String message) {
            messages.add(message);
        }

        @Override
        public void sendMessage(Component message) {
            messages.add(PlainTextComponentSerializer.plainText().serialize(message));
        }

        private List<String> messages() {
            return List.copyOf(messages);
        }
    }
}
