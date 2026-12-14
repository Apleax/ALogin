package xyz.apleax.ALogin.Service.Account;

/**
 * 单个 IP 的 24h 发信配额状态（不可变值对象，由 {@code Caffeine} 的 {@code asMap().compute} 原子替换）。
 * <p>
 * 规格 §3.4 的"日上限默认 10 封/账号 + 30 封/IP"：账号维度落库（{@code login_throttle.send_count}），
 * IP 维度没有列可放，因此只放内存（重启失效可接受，当前单实例）。
 *
 * @param windowStart 24h 窗口起点（epoch 毫秒）
 * @param count       窗口内已提交的发送次数
 * @author Apleax
 */
public record IpSendQuota(long windowStart, int count) {
}
