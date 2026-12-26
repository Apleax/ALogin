package xyz.apleax.ALogin.Geyser;

/**
 * 双因素第二步的纯状态判定: 不依赖 Geyser、网络与系统时钟, 方便单测覆盖过期与错误分支。
 * <p>
 * 本地过期时间只用于解释服务端拒绝(401016/503030), 成功与否始终以服务端为准。
 *
 * @author Apleax
 */
final class TwoFactorGate {
    private TwoFactorGate() {
    }

    /**
     * 每连接待验证状态(只放内存): 重新输入密码成功之前一直沿用同一挑战
     */
    record Pending(String email, String challengeToken, long expiresAt) {
        /**
         * 本地是否已到期: 到达 expiresAt 即视为已过期
         */
        boolean isExpired(long nowMillis) {
            return nowMillis >= expiresAt;
        }
    }

    /**
     * 收到第二步验证结果后登录侧要做的下一步
     */
    enum Next {
        /** 服务端已签发 token, 继续原 handoff -> bindXuidAsync -> transfer 收尾 */
        SUCCEED,
        /** 保留 pending, 重开第二步表单并显示服务端描述 */
        RETRY_TWO_FACTOR,
        /** 本地挑战已过期: 清理 pending, 回账号密码表单并提示重新登录 */
        RESTART_LOGIN_EXPIRED,
        /** 清理 pending, 回账号密码表单并显示服务端描述 */
        RESTART_LOGIN
    }

    /**
     * 第二步验证返回后的分支:
     * <ul>
     *     <li>成功: 直接收尾(即使本地时钟已过 expiresAt)</li>
     *     <li>401016: 本地未过期则留第二步重试; 已过期则回第一步提示重新登录</li>
     *     <li>429005: 冷却中, 一律清理 pending 回第一步并显示服务端描述</li>
     *     <li>503030: 本地未过期则留第二步; 已过期则回第一步</li>
     *     <li>其它失败(网络/非 JSON/其它业务码): 清理 pending 回第一步并显示提示</li>
     * </ul>
     */
    static Next onVerifyResult(ALoginClient.Result result, Pending pending, long nowMillis) {
        if (result.success()) return Next.SUCCEED;
        boolean expired = pending.isExpired(nowMillis);
        return switch (result.code()) {
            case ALoginClient.CODE_TWO_FACTOR_INVALID ->
                    expired ? Next.RESTART_LOGIN_EXPIRED : Next.RETRY_TWO_FACTOR;
            case ALoginClient.CODE_TWO_FACTOR_THROTTLED -> Next.RESTART_LOGIN;
            case ALoginClient.CODE_TWO_FACTOR_UNAVAILABLE ->
                    expired ? Next.RESTART_LOGIN_EXPIRED : Next.RETRY_TWO_FACTOR;
            default -> Next.RESTART_LOGIN;
        };
    }

    /**
     * 提交空动态码: 不请求后端(避免白耗一次失败计数), 未过期留第二步重试, 已过期回第一步
     */
    static Next onBlankCode(Pending pending, long nowMillis) {
        return pending.isExpired(nowMillis) ? Next.RESTART_LOGIN_EXPIRED : Next.RETRY_TWO_FACTOR;
    }
}
