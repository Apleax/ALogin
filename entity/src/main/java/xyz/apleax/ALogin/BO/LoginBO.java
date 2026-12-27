package xyz.apleax.ALogin.BO;

import lombok.Data;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;

/**
 * @author Apleax
 */
@Data
public class LoginBO {
    private String account;
    private String qq_account;
    private String email;
    private String password;
    private String real_ip;
    /**
     * 邮箱验证码：仅在返回 401012 后由前端补传，可空（长度校验在 VO 的 {@code @Length(4,4)}）
     */
    private String verify_code;
    private AccountType account_type;
    /**
     * 登录设备（终端）类型，决定同端互斥的范围；由服务端入口判定，不接受客户端自报
     */
    private LoginDevice device;
    /**
     * B5 DES-01 M2：本次登录请求是否由内部共享密钥（{@code X-ALogin-Key}，仅 Geyser 扩展持有）代发。
     * <p>
     * <b>只由服务端</b> {@code Account.resolveDevice} 在校验共享密钥通过后置位，不是 VO 绑定字段、客户端无法自报。
     * 基岩表单密码登录的 {@link #account_type} 是 EMAIL/ACCOUNT（不是 BEDROCK_XUID），因此跳过
     * {@code last_login_ip} 更新只能依据本标记，不能按设备键或登录方式推断：扩展代发时 {@link #real_ip}
     * 是扩展所在机器而不是玩家，写入会污染玩家数据。
     */
    private boolean internalProxy;
}
