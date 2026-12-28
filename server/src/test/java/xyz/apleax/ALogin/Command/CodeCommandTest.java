package xyz.apleax.ALogin.Command;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minestom.server.command.CommandManager;
import net.minestom.server.command.CommandParser;
import net.minestom.server.command.ConsoleSender;
import net.minestom.server.command.ExecutableCommand;
import net.minestom.server.command.builder.CommandResult;
import net.minestom.server.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.testsupport.SolonTestSupport;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

/**
 * /code（别名 /c）指令：名称别名、默认用法、非玩家提示与对 LoginCommand 的委托。
 */
class CodeCommandTest {
    private RecordingLoginCommand loginCommand;
    private CodeCommand codeCommand;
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
        loginCommand = new RecordingLoginCommand();
        codeCommand = new CodeCommand(loginCommand);
        manager = new CommandManager();
        manager.register(codeCommand);
        console = new RecordingConsoleSender();
    }

    @AfterEach
    void tearDown() {
        loginCommand.stop();
    }

    @Test
    void nameAndAlias() {
        assertEquals("code", codeCommand.getName());
        assertArrayEquals(new String[]{"c"}, codeCommand.getAliases());
    }

    @Test
    void defaultExecutorShowsUsageForNameAndAlias() {
        manager.execute(console, "code");
        manager.execute(console, "c");

        assertEquals(List.of("用法: /code <6位动态码>", "用法: /code <6位动态码>"), console.messages());
        assertEquals("用法: /code <6位动态码>", CodeCommand.USAGE);
        assertEquals(0, loginCommand.calls);
    }

    @Test
    void nonPlayerIsRejectedForNameAndAlias() {
        CommandResult byName = manager.execute(console, "code 123456");
        CommandResult byAlias = manager.execute(console, "c 123456");

        assertEquals(CommandResult.Type.SUCCESS, byName.getType());
        assertEquals(CommandResult.Type.SUCCESS, byAlias.getType());
        assertEquals(List.of("该指令只能由玩家执行", "该指令只能由玩家执行"), console.messages());
        assertEquals(0, loginCommand.calls, "非玩家不得进入双因素验证");
    }

    @Test
    void playerCodeDelegatesToLoginCommandForNameAndAlias() {
        Player player = mock(Player.class);

        assertEquals(ExecutableCommand.Result.Type.SUCCESS, executeForPlayer(player, "code 123456"));
        assertEquals(1, loginCommand.calls);
        assertSame(player, loginCommand.lastPlayer);
        assertEquals("123456", loginCommand.lastCode);

        assertEquals(ExecutableCommand.Result.Type.SUCCESS, executeForPlayer(player, "c 654321"));
        assertEquals(2, loginCommand.calls);
        assertSame(player, loginCommand.lastPlayer);
        assertEquals("654321", loginCommand.lastCode);
    }

    /**
     * 绕过 CommandManager#execute 对 Player 触发 PlayerCommandEvent（需要完整 Minestom 服务进程），
     * 直接执行解析出的可执行命令，覆盖真实的语法解析与回调路径。
     */
    private ExecutableCommand.Result.Type executeForPlayer(Player player, String command) {
        CommandParser.Result parsed = manager.parseCommand(player, command);
        return parsed.executable().execute(player).type();
    }

    private static final class RecordingLoginCommand extends LoginCommand {
        private int calls;
        private Player lastPlayer;
        private String lastCode;

        private RecordingLoginCommand() {
            super(null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        }

        @Override
        void submitTwoFactorCode(Player player, String code) {
            calls++;
            lastPlayer = player;
            lastCode = code;
        }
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
