package xyz.apleax.ALogin.VO;

import lombok.Data;

/**
 * 暂停或恢复双因素验证：两种状态切换都必须携带当前生效验证器生成的 TOTP 动态码。
 *
 * @author Apleax
 */
@Data
public class TwoFactorToggleVO {
    /**
     * {@code false} 暂停双因素校验（保留绑定）；{@code true} 使用原绑定恢复启用。
     */
    private Boolean enabled;
    /**
     * 当前生效验证器的 6 位动态码。
     */
    private String code;
}
