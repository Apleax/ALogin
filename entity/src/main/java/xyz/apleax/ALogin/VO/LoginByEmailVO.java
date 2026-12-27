package xyz.apleax.ALogin.VO;

import lombok.Data;
import org.noear.solon.validation.annotation.Length;
import org.noear.solon.validation.annotation.NotBlank;

/**
 * @author Apleax
 */
@Data
public class LoginByEmailVO implements LoginVO {
    /**
     * 邮箱
     */
    @NotBlank(message = "邮箱不能为空")
    private String email;
    /**
     * 密码
     */
    @NotBlank(message = "密码不能为空")
    @Length(min = 6, max = 24, message = "密码长度必须在6-24之间")
    private String password;
    /**
     * 邮箱验证码：仅在返回 401012 后由前端补传，可空
     */
    @Length(min = 4, max = 4, message = "验证码长度为4位")
    private String verify_code;
}
