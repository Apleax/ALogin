package xyz.apleax.ALogin.VO;

import lombok.Data;

/**
 * 确认绑定或关闭双因素验证时提交的 6 位动态码。
 *
 * @author Apleax
 */
@Data
public class TwoFactorCodeVO {
    private String code;
}
