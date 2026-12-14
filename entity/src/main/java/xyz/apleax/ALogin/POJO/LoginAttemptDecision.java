package xyz.apleax.ALogin.POJO;

/**
 * 一次密码登录尝试的判定结果（限流状态机与 pepper 版本的统一出口）
 *
 * @author Apleax
 */
public enum LoginAttemptDecision {
    /**
     * 放行：继续验密
     */
    ALLOW,
    /**
     * 需要邮箱验证码挑战（401012）
     */
    CHALLENGE_REQUIRED,
    /**
     * 账号锁定中（429002）
     */
    LOCKED,
    /**
     * 来源 IP 冷却中（429003）
     */
    IP_THROTTLED,
    /**
     * pepper 版本已过保留期（401014）
     */
    PEPPER_EXPIRED
}
