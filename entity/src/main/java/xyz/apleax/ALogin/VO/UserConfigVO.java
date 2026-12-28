package xyz.apleax.ALogin.VO;

import xyz.apleax.ALogin.Enum.TwoFactorStatus;

/**
 * 用户配置（自动登录开关 + 双因素验证状态）。自动登录缺省即开启。
 *
 * @param twoFactorEnabled 只读派生值：仅双因素当前处于强制校验状态才为 true，暂停/未绑定为 false
 * @param twoFactorStatus  双因素三态：未绑定 DISABLED、已启用 ENABLED、已绑定但暂停 PAUSED
 * @author Apleax
 */
public record UserConfigVO(boolean autoLoginJava, boolean autoLoginBedrock,
                           boolean twoFactorEnabled, TwoFactorStatus twoFactorStatus) {
}
