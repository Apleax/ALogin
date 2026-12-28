package xyz.apleax.ALogin.VO;

import lombok.Data;

/**
 * 发起首次绑定：必须再次提供当前密码；已绑定（启用或暂停）的账号不允许重复绑定，需先解绑。
 * 当前密码校验触发登录限流的邮箱验证码挑战时，再带上 {@code verifyCode} 重试。
 *
 * @author Apleax
 */
@Data
public class TwoFactorSetupVO {
    private String password;
    private String verifyCode;
}
