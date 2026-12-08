package xyz.apleax.ALogin.Util;

import org.noear.solon.annotation.Managed;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 已标记为基岩版的在线玩家 UUID 集合
 *
 * @author Apleax
 */
@Managed
public class BedrockPlayerRegistry {
    private final Set<UUID> players = ConcurrentHashMap.newKeySet();

    /**
     * 标记玩家为基岩版
     *
     * @param uuid 玩家 UUID
     */
    public void mark(UUID uuid) {
        players.add(uuid);
    }

    /**
     * 玩家是否已被标记为基岩版
     *
     * @param uuid 玩家 UUID
     * @return 已标记返回 true
     */
    public boolean contains(UUID uuid) {
        return players.contains(uuid);
    }

    /**
     * 移除标记，玩家断线时调用
     *
     * @param uuid 玩家 UUID
     */
    public void remove(UUID uuid) {
        players.remove(uuid);
    }
}
