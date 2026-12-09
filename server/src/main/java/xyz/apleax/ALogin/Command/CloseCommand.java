package xyz.apleax.ALogin.Command;

import lombok.extern.slf4j.Slf4j;
import net.kyori.adventure.text.Component;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.builder.Command;
import net.minestom.server.entity.Player;
import org.noear.solon.annotation.Condition;
import org.noear.solon.annotation.Managed;

/**
 * 基岩版登录表单关闭指令：立即断开执行该指令的玩家
 *
 * @author Apleax
 */
@Slf4j
@Managed
@Condition(onClass = MinecraftServer.class)
public class CloseCommand extends Command {

    public CloseCommand() {
        super("aloginclose");
        setDefaultExecutor((sender, _) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("该指令只能由玩家执行");
                return;
            }
            log.debug("Bedrock form closed, kick player={}", player.getUuid());
            player.kick(Component.text("已断开连接，可重新选择服务器"));
        });
    }
}
