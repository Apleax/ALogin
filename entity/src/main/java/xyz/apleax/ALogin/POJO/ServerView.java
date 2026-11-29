package xyz.apleax.ALogin.POJO;

/**
 * 服务器状态的对外视图：在存储态之上叠加「心跳是否还在有效期内」与「代理端是否可用」的推导。
 * <p>
 * 判定规则（唯一实现在 {@code ServerRegistry#list()}）：
 * <ul>
 *     <li>代理（platform=velocity）超过 15 秒没上报 → 自身不可用，原因 {@code heartbeat-timeout}</li>
 *     <li>代理不可用时，所有子服一律不可用，原因 {@code proxy-offline}</li>
 *     <li>子服超过 30 秒没上报 → 自身不可用，原因 {@code heartbeat-timeout}</li>
 *     <li>不可用时人数/TPS/MSPT 一律为 {@code null}，避免把上一次的旧值当现状</li>
 * </ul>
 *
 * @param available         是否可用（可直接对外展示为"在线"）
 * @param unavailableReason 不可用原因；可用时为 {@code null}
 * @author Apleax
 */
public record ServerView(String serverId, String platform, String name, String mcVersion,
                         boolean available, String unavailableReason, long lastSeen,
                         Integer onlinePlayers, Integer maxPlayers, Double tps, Double mspt) {
}
