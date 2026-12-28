package xyz.apleax.ALogin.Command;

import net.minestom.server.MinecraftServer;
import net.minestom.server.command.builder.Command;
import net.minestom.server.command.builder.arguments.ArgumentType;
import net.minestom.server.command.builder.arguments.ArgumentWord;
import net.minestom.server.entity.Player;
import org.noear.solon.annotation.Condition;
import org.noear.solon.annotation.Managed;

/**
 * 游戏内双因素验证指令 {@code /code <6位动态码>}（别名 {@code /c}）。
 * 只负责参数与玩家判定；冷却、执行器生命周期与待验证挑战全部复用 {@link LoginCommand}。
 *
 * @author Apleax
 */
@Managed
@Condition(onClass = MinecraftServer.class)
public class CodeCommand extends Command {
    static final String USAGE = "用法: /code <6位动态码>";
    static final String PLAYER_ONLY = "该指令只能由玩家执行";

    private final LoginCommand loginCommand;

    public CodeCommand(LoginCommand loginCommand) {
        super("code", "c");
        this.loginCommand = loginCommand;

        setDefaultExecutor((sender, _) -> sender.sendMessage(USAGE));

        ArgumentWord codeWord = ArgumentType.Word("code");
        addSyntax((sender, context) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(PLAYER_ONLY);
                return;
            }
            loginCommand.submitTwoFactorCode(player, context.get(codeWord));
        }, codeWord);
    }
}
