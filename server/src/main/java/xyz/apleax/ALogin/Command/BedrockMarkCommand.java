package xyz.apleax.ALogin.Command;

import lombok.extern.slf4j.Slf4j;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.builder.Command;
import net.minestom.server.entity.Player;
import org.noear.solon.annotation.Condition;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.Util.BedrockPlayerRegistry;

/**
 * 基岩版标记指令：把执行该指令的玩家标记为基岩版
 *
 * @author Apleax
 */
@Slf4j
@Managed
@Condition(onClass = MinecraftServer.class)
public class BedrockMarkCommand extends Command {
    private final BedrockPlayerRegistry registry;

    public BedrockMarkCommand(BedrockPlayerRegistry registry) {
        super("aloginbedrock");
        this.registry = registry;
        setDefaultExecutor((sender, _) -> {
            if (!(sender instanceof Player player)) return;
            registry.mark(player.getUuid());
            log.debug("Bedrock player marked, player={}", player.getUuid());
        });
    }
}
