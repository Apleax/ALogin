package xyz.apleax.ALogin.Service.TwoFactor;

import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;

/**
 * 密码已通过、尚待 TOTP 的登录上下文。存进程内，不含密码。
 *
 * @param passwordFingerprint 账号当前口令哈希/盐/pepper 版本的摘要；重置密码后旧挑战自动失效
 * @author Apleax
 */
public record LoginChallengeData(
        String account,
        String credentialId,
        String passwordFingerprint,
        LoginDevice device,
        boolean internalProxy,
        String realIp,
        AccountType accountType,
        String gameToken) {
}
