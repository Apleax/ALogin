package xyz.apleax.ALogin.VO;

import lombok.Data;
import org.noear.solon.validation.annotation.NotBlank;
import org.noear.solon.validation.annotation.Pattern;

/**
 * 基岩版登录交接消费请求（仅游戏侧 Geyser 携带密钥调用）
 *
 * @author Apleax
 */
@Data
public class BedrockConsumeHandoffVO {
    /**
     * Xbox 账号的 XUID
     */
    @NotBlank(message = "XUID 不能为空")
    private String xuid;
    /**
     * 服务器标识，与登录侧 Geyser 配置的 server-id 一致
     */
    @NotBlank(message = "服务器标识不能为空")
    @Pattern(value = "^[A-Za-z0-9._-]{1,32}$", message = "服务器标识非法")
    private String serverId;
}
