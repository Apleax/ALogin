package xyz.apleax.ALogin.VO;

import lombok.Data;
import org.noear.solon.validation.annotation.NotBlank;

/**
 * 登录验证码请求（挑战态重发）
 *
 * @author Apleax
 */
@Data
public class LoginVerifyCodeVO implements VerifyCodeVO {
    @NotBlank(message = "邮箱不能为空")
    String email;
}
