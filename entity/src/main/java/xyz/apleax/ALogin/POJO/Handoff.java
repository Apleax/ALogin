package xyz.apleax.ALogin.POJO;

/**
 * 基岩版登录交接票据：登录侧 Geyser 签发、游戏侧 Geyser 一次性消费（TTL 60s，缓存内不落库）
 *
 * @param token    登录侧拿到的 sa-token，消费后由游戏侧写入进服 cookie
 * @param account  该 token 对应的账号
 * @param issuedAt 签发时间（毫秒时间戳）
 * @author Apleax
 */
public record Handoff(String token, String account, long issuedAt) {
}
