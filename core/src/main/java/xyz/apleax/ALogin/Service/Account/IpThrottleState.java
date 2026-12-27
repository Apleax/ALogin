package xyz.apleax.ALogin.Service.Account;

/**
 * IP 密码失败窗口状态（不可变值对象，由 {@code Caffeine} 的 {@code asMap().compute} 原子替换）。
 * <p>
 * 只放内存、重启即失效（规格 §3.3 明确可接受）；账号级计数才是落库的真相源。
 *
 * @param windowStart  当前 10 分钟窗口起点（epoch 毫秒）
 * @param failures     窗口内密码失败次数
 * @param coolingUntil 冷却截止时间（epoch 毫秒）；{@code <= now} 表示未冷却
 * @author Apleax
 */
public record IpThrottleState(long windowStart, int failures, long coolingUntil) {

    /**
     * 空状态：窗口未开始、无失败、未冷却
     */
    public static IpThrottleState empty(long now) {
        return new IpThrottleState(now, 0, 0L);
    }

    /**
     * 当前是否处于冷却中
     */
    public boolean cooling(long now) {
        return coolingUntil > now;
    }

    /**
     * 冷却剩余毫秒（未冷却返回 0）
     */
    public long coolingRemaining(long now) {
        return Math.max(0L, coolingUntil - now);
    }
}
