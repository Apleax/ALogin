package xyz.apleax.ALogin.VO;

/**
 * 用户配置（自动登录开关 + 双因素验证状态）。自动登录缺省即开启。
 *
 * @param twoFactorEnabled 只读派生值：存在已生效的 TOTP 凭据才为 true
 * @author Apleax
 */
public record UserConfigVO(boolean autoLoginJava, boolean autoLoginBedrock, boolean twoFactorEnabled) {
}
