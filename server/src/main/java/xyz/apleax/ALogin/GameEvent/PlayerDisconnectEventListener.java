package xyz.apleax.ALogin.GameEvent;

import cn.dev33.satoken.temp.SaTempUtil;
import net.minestom.server.MinecraftServer;
import net.minestom.server.event.EventListener;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.instance.InstanceManager;
import org.jetbrains.annotations.NotNull;
import org.noear.solon.annotation.Condition;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.MinestomServerInit;
import xyz.apleax.ALogin.Command.GameTwoFactorPendingService;
import xyz.apleax.ALogin.Service.Premium.PremiumAssertionService;
import xyz.apleax.ALogin.Util.BedrockPlayerRegistry;

import java.util.Optional;
import java.util.UUID;

/**
 *
 *
 * @author Apleax
 */
@Managed(index = -999)
@Condition(onClass = MinecraftServer.class)
public class PlayerDisconnectEventListener implements EventListener<@NotNull PlayerDisconnectEvent> {
    private final InstanceManager instanceManager;
    private final PremiumAssertionService assertionService;
    private final BedrockPlayerRegistry bedrockPlayerRegistry;
    private final GameTwoFactorPendingService twoFactorPending;

    public PlayerDisconnectEventListener(InstanceManager instanceManager,
                                         PremiumAssertionService assertionService,
                                         BedrockPlayerRegistry bedrockPlayerRegistry,
                                         GameTwoFactorPendingService twoFactorPending) {
        this.instanceManager = instanceManager;
        this.assertionService = assertionService;
        this.bedrockPlayerRegistry = bedrockPlayerRegistry;
        this.twoFactorPending = twoFactorPending;
    }

    @Override
    public @NotNull Class<@NotNull PlayerDisconnectEvent> eventType() {
        return PlayerDisconnectEvent.class;
    }

    @Override
    public @NotNull Result run(@NotNull PlayerDisconnectEvent event) {
        bedrockPlayerRegistry.remove(event.getPlayer().getUuid());
        twoFactorPending.remove(event.getPlayer().getUuid());
        try {
            // 必须先摘登记再注销实例：unregisterInstance 会再次触发 PlayerDisconnectEvent，
            // 此时 map 里若还留着当前实例，监听器会再次注销并无限递归（日志里的 StackOverflowError）
            UUID instanceUuid = MinestomServerInit.playerInstanceMap.remove(event.getPlayer().getUuid());
            if (instanceUuid != null) {
                Optional.ofNullable(instanceManager.getInstance(instanceUuid))
                        .ifPresent(instanceManager::unregisterInstance);
            }
        } finally {
            assertionService.discard(event.getPlayer().getUuid());
            SaTempUtil.getTempTokenList(event.getPlayer().getUuid()).forEach(
                    SaTempUtil::deleteToken
            );
        }
        return Result.SUCCESS;
    }
}
