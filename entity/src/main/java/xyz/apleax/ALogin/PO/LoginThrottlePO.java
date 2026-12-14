package xyz.apleax.ALogin.PO;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 登录限流状态（每账号一行，对应表 {@code login_throttle}）
 * <p>
 * 时间字段统一为 epoch 毫秒；{@code account} 即主键。字段与登录限流规格 §4.1 的列一一对应。
 *
 * @author Apleax
 */
@Data
@TableName("login_throttle")
@AllArgsConstructor
@NoArgsConstructor
public class LoginThrottlePO {
    /**
     * 账号（主键）
     */
    @TableId(value = "account", type = IdType.INPUT)
    private String account;
    /**
     * 30 分钟窗口起点(ms)
     */
    private Long windowStart;
    /**
     * 窗口内密码失败次数
     */
    private Integer failCount;
    /**
     * 是否需要邮箱验证码
     */
    private Boolean challengeRequired;
    /**
     * 最近发送验证码时间(ms)
     */
    private Long challengeSentAt;
    /**
     * 24h 内发送次数
     */
    private Integer sendCount;
    /**
     * 24h 发送窗口起点(ms)
     */
    private Long sendWindowStart;
    /**
     * 验证码通过后的可尝试截止(ms)
     */
    private Long verifiedUntil;
    /**
     * 验证码通过后的密码失败次数
     */
    private Integer withCodeFailCount;
    /**
     * 锁定截止(ms)
     */
    private Long lockedUntil;
    /**
     * 最近失败 IP
     */
    private String lastFailIp;
    /**
     * 更新时间(ms)
     */
    private Long updatedAt;
}
