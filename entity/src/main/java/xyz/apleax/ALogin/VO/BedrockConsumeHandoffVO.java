package xyz.apleax.ALogin.VO;

import lombok.Data;

/**
 * 基岩版登录交接消费请求（仅游戏侧 Geyser 携带密钥调用）
 *
 * @author Apleax
 */
@Data
public class BedrockConsumeHandoffVO {
    /**
     * Xbox 账号的 XUID，十进制数字
     */
    private String xuid;
    /**
     * 服务器标识，与登录侧 Geyser 配置的 server-id 一致；1-32 位字母、数字、点、下划线、短横线
     */
    private String serverId;
}
