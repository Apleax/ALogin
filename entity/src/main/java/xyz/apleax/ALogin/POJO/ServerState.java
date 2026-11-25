package xyz.apleax.ALogin.POJO;

/**
 * 服务器代理上报的状态
 *
 * @author Apleax
 */
public record ServerState(String serverId, String platform, String name, String mcVersion,
                          boolean online, long lastSeen, Integer onlinePlayers, Integer maxPlayers,
                          Double tps, Double mspt, Long avgPing) {
}
