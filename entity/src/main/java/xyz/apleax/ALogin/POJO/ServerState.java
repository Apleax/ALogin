package xyz.apleax.ALogin.POJO;

/**
 * 服务器代理上报的存储态（后端内部使用，不直接对外）
 * <p>
 * 这是"最后一次收到上报时的原始记录"，不包含可用性推导；对外展示请用 {@link ServerView}。
 * 网络延迟指标已移除：玩家网络环境差异过大，不计入统计。
 *
 * @author Apleax
 */
public record ServerState(String serverId, String platform, String name, String mcVersion,
                          boolean online, long lastSeen, Integer onlinePlayers, Integer maxPlayers,
                          Double tps, Double mspt) {
}
