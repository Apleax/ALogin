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
 * 待确认的 TOTP 密钥（每账号至多一行；确认成功前不影响已生效凭据）。
 *
 * @author Apleax
 */
@Data
@TableName(value = "two_factor_enrollment", autoResultMap = true)
@AllArgsConstructor
@NoArgsConstructor
public class TwoFactorEnrollmentPO {
    @TableId(value = "account", type = IdType.INPUT)
    private String account;
    private String credentialId;
    @TableField(typeHandler = BytesTypeHandler.class)
    private byte[] secretCiphertext;
    private Integer keyVersion;
    private Long expiresAt;
    private Long createdAt;
}
