package xyz.apleax.ALogin.PO;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import xyz.apleax.ALogin.TypeHandler.BytesTypeHandler;

/**
 * 双因素验证绑定凭据（每账号至多一行，始终保留密文与凭据代次；有行表示已绑定）。
 * <p>
 * {@link #enabled} 为 {@code true}（或缺省未赋值，库内默认取 true）时 TOTP 强制校验生效（密码登录必须通过 TOTP）；
 * 仅明确为 {@code false} 时暂停校验，仅保留绑定凭据，密码登录不强制 TOTP。解绑才会删除该行。
 *
 * @author Apleax
 */
@Data
@TableName(value = "account_two_factor", autoResultMap = true)
@AllArgsConstructor
@NoArgsConstructor
public class AccountTwoFactorPO {
    @TableId(value = "account", type = IdType.INPUT)
    private String account;
    /**
     * 凭据代次：每次解绑后重新绑定生成新值；待登录挑战只对签发时的那一份有效。
     */
    private String credentialId;
    /**
     * AES-GCM 密文（格式见 TwoFactorKeyService），不存明文密钥。
     */
    @TableField(typeHandler = BytesTypeHandler.class)
    private byte[] secretCiphertext;
    private Integer keyVersion;
    /**
     * 已成功消费的最大 TOTP 时间步；小于等于它的码不再接受，防重放。
     */
    private Long lastUsedStep;
    private Long createdAt;
    private Long updatedAt;
    /**
     * 是否启用 TOTP 强制校验（库内 NOT NULL DEFAULT 1/TRUE）：仅明确 {@code false} 为暂停（PAUSED），
     * 其余（{@code true} 或未赋值的默认情况）有行即按启用处理。
     */
    private Boolean enabled;
}
