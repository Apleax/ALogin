package xyz.apleax.ALogin.Service.Agent;

import java.util.UUID;

/**
 * 向已认证的服务器 agent 广播一次皮肤刷新
 *
 * @author Apleax
 */
public interface SkinRefreshBroadcaster {

    /**
     * 单向广播；不等待、不接收 agent 执行结果
     *
     * @param playerUuid 目标玩家 UUID，只用于 agent 定位在线玩家
     * @param value      textures 属性的已签名 value
     * @param signature  textures 属性的 signature
     */
    void broadcastSkinRefresh(UUID playerUuid, String value, String signature);
}
