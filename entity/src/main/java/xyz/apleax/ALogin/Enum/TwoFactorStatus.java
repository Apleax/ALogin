package xyz.apleax.ALogin.Enum;

/**
 * 账号双因素验证生命周期状态。
 *
 * <p>没有已绑定凭据为 {@link #DISABLED}；绑定凭据存在且启用登录校验为 {@link #ENABLED}；
 * 凭据保留但暂时不参与登录校验为 {@link #PAUSED}。暂停期间可用同一个验证器恢复，无需重新绑定。
 *
 * @author Apleax
 */
public enum TwoFactorStatus {
    /**
     * 未绑定双因素验证。
     */
    DISABLED,
    /**
     * 已绑定且启用，密码登录必须完成 TOTP 第二步校验。
     */
    ENABLED,
    /**
     * 已绑定但暂停，密码登录不要求 TOTP；恢复启用需验证当前 TOTP。
     */
    PAUSED
}
