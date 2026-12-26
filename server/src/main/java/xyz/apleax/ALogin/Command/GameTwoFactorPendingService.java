package xyz.apleax.ALogin.Command;

import org.noear.solon.annotation.Managed;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 游戏内 /l 已通过密码、等待 /l code 的玩家级待验证状态（只存内存，不暴露挑战令牌）。
 * 玩家下线由断线监听器清理；重复发起密码登录会替换该玩家旧状态。
 *
 * @author Apleax
 */
@Managed
public class GameTwoFactorPendingService {
    private final Clock clock;
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

    public GameTwoFactorPendingService() {
        this(Clock.systemUTC());
    }

    GameTwoFactorPendingService(Clock clock) {
        this.clock = clock;
    }

    public void put(UUID playerId, String challengeToken, long expiresAt, String account) {
        pending.put(playerId, new Pending(challengeToken, expiresAt, account));
    }

    /**
     * 读取仍有效的待验证状态；已过期立即清除并返回 null。
     */
    public Pending get(UUID playerId) {
        Pending current = pending.get(playerId);
        if (current == null) return null;
        if (current.expiresAt() <= clock.millis()) {
            pending.remove(playerId, current);
            return null;
        }
        return current;
    }

    public void remove(UUID playerId) {
        pending.remove(playerId);
    }

    /**
     * 仅当仍是同一笔待验证状态时条件清理；旧异步回调不得误删后来发起的新登录。
     */
    public boolean remove(UUID playerId, Pending expected) {
        return expected != null && pending.remove(playerId, expected);
    }

    public int size() {
        return pending.size();
    }

    public record Pending(String challengeToken, long expiresAt, String account) {
    }
}
