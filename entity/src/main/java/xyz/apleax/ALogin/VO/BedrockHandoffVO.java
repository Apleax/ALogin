package xyz.apleax.ALogin.VO;

import lombok.Data;

/**
 * 基岩版登录交接签发请求（仅 Geyser 扩展携带密钥调用）
 *
 * @author Apleax
 */
@Data
public class BedrockHandoffVO {
    /**
     * Xbox 账号的 XUID，十进制数字
     */
    private String xuid;
    /**
     * 登录侧拿到的 sa-token，用于确定要交接的账号
     */
    private String token;
    /**
     * 服务器标识，与游戏侧 Geyser 配置的 server-id 一致；1-32 位字母、数字、点、下划线、短横线
     */
    private String serverId;
}
