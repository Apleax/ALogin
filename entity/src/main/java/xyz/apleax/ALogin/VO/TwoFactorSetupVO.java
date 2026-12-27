package xyz.apleax.ALogin.VO;

import lombok.Data;

/**
 * 发起绑定或换绑：必须再次提供当前密码；已开启账号换绑时还要提供当前动态码。
 * 当前密码校验触发登录限流的邮箱验证码挑战时，再带上 {@code verifyCode} 重试。
 *
 * @author Apleax
 */
@Data
public class TwoFactorSetupVO {
    private String password;
    private String currentCode;
    private String verifyCode;
}
