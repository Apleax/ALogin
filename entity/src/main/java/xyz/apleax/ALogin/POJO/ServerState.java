package xyz.apleax.ALogin.POJO;

/**
 * 服务器代理上报的状态
 *
 * @author Apleax
 */
public record ServerState(String serverId, String platform, String name, String mcVersion,
                          boolean online, long lastSeen, int onlinePlayers, Integer maxPlayers,
                          Double tps, Double mspt, Long avgPing) {

    /**
     * 保留身份信息，替换在线状态与指标
     */
    public ServerState with(boolean online, long lastSeen, int onlinePlayers, Integer maxPlayers,
                            Double tps, Double mspt, Long avgPing) {
        return new ServerState(serverId, platform, name, mcVersion,
                online, lastSeen, onlinePlayers, maxPlayers, tps, mspt, avgPing);
    }
}
