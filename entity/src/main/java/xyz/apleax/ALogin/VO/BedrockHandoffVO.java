package xyz.apleax.ALogin.VO;

import lombok.Data;
import org.noear.solon.validation.annotation.NotBlank;
import org.noear.solon.validation.annotation.Pattern;

/**
 * 基岩版登录交接签发请求（仅 Geyser 扩展携带密钥调用）
 *
 * @author Apleax
 */
@Data
public class BedrockHandoffVO {
    /**
     * Xbox 账号的 XUID
     */
    @NotBlank(message = "XUID 不能为空")
    private String xuid;
    /**
     * 登录侧拿到的 sa-token，用于确定要交接的账号
     */
    @NotBlank(message = "登录令牌不能为空")
    private String token;
    /**
     * 服务器标识，与游戏侧 Geyser 配置的 server-id 一致
     */
    @NotBlank(message = "服务器标识不能为空")
    @Pattern(value = "^[A-Za-z0-9._-]{1,32}$", message = "服务器标识非法")
    private String serverId;
}
