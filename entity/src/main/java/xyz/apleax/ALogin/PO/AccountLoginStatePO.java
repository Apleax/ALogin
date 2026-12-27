package xyz.apleax.ALogin.PO;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 账号登录态（每账号一行，对应表 {@code account_login_state}）
 *
 * @author Apleax
 */
@Data
@TableName("account_login_state")
@AllArgsConstructor
@NoArgsConstructor
public class AccountLoginStatePO {
    /**
     * 账号（主键）
     */
    @TableId(value = "account", type = IdType.INPUT)
    private String account;
    /**
     * 最后登录 IP
     */
    private String lastLoginIp;
    /**
     * 最后成功登录时间（epoch 毫秒）；NULL=升级后尚未成功登录
     */
    private Long lastLoginTime;
    /**
     * 更新时间（epoch 毫秒）
     */
    private Long updatedAt;
}
