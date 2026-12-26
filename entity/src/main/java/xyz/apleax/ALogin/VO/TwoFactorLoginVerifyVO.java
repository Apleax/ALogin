package xyz.apleax.ALogin.VO;

import lombok.Data;

/**
 * 密码已验证后的第二步登录：挑战凭证 + 动态码。
 *
 * @author Apleax
 */
@Data
public class TwoFactorLoginVerifyVO {
    private String challengeToken;
    private String code;
}
