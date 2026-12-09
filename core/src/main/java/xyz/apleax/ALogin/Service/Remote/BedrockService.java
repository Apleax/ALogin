package xyz.apleax.ALogin.Service.Remote;

import org.noear.dami2.solon.annotation.DamiTopic;

/**
 * 基岩版（XUID）免密登录、绑定与登录交接服务契约（Dami LPC topic: bedrock）
 *
 * @author Apleax
 */
@DamiTopic("bedrock")
public interface BedrockService {
    /**
     * 已绑定 XUID 的免密登录
     *
     * @param key  共享密钥（须与 Premium.assertion.secret 一致）
     * @param xuid Xbox 账号的 XUID
     * @param name 基岩版游戏名（可为空）
     * @return 可写入进服 cookie 的 sa-token
     */
    String autoLogin(String key, String xuid, String name);

    /**
     * 把 XUID 绑定到 token 对应的账号
     *
     * @param key   共享密钥（须与 Premium.assertion.secret 一致）
     * @param token 密码登录返回的 sa-token
     * @param xuid  Xbox 账号的 XUID
     * @param name  基岩版游戏名（可为空）
     */
    void bind(String key, String token, String xuid, String name);

    /**
     * 签发登录交接票据（登录侧 Geyser → 游戏侧 Geyser）
     *
     * @param key      共享密钥（须与 Premium.assertion.secret 一致）
     * @param xuid     Xbox 账号的 XUID
     * @param token    登录侧拿到的 sa-token
     * @param serverId 服务器标识（须与游戏侧配置一致）
     * @return 固定 true，失败以 ApiException 抛出
     */
    boolean handoff(String key, String xuid, String token, String serverId);

    /**
     * 消费登录交接票据（一次性），返回签发时保存的 sa-token
     *
     * @param key      共享密钥（须与 Premium.assertion.secret 一致）
     * @param xuid     Xbox 账号的 XUID
     * @param serverId 服务器标识（须与登录侧配置一致）
     * @return 登录侧签发的 sa-token
     */
    String consumeHandoff(String key, String xuid, String serverId);

    /**
     * 解除当前登录账号的基岩版绑定
     */
    void unbindBedrock();
}
