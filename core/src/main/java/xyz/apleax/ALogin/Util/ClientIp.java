package xyz.apleax.ALogin.Util;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 客户端 IP 判据：所有登录入口（网页/游戏指令/正版断言）共用同一份规则，
 * 避免同一段校验在多处复制后逐渐走样（曾出现"登录入口校验、断言入口只归一化"的偏差）。
 * <p>
 * <b>信任边界</b>：{@code X-Forwarded-For}/{@code X-Real-IP} 是客户端可任意伪造的请求头，
 * 默认一律不采信，只取 TCP 连接对端地址；只有对端本身在配置的受信代理白名单里时才解析转发头
 * （见 {@link #resolve(String, String, String, Set)}）。IP 半句只做字面量语法校验，绝不触发 DNS。
 *
 * @author Apleax
 */
public final class ClientIp {
    /**
     * 纯 IP 文本的长度上限（IPv6 字面量最长 45 字符）
     */
    public static final int MAX_LENGTH = 45;
    /**
     * 反代/WAF 常用的客户端 IP 头（仅在连接来自受信代理时才读取）
     */
    public static final String HEADER_FORWARDED_FOR = "X-Forwarded-For";
    /**
     * 单 IP 的客户端 IP 头（仅在连接来自受信代理时才读取）
     */
    public static final String HEADER_REAL_IP = "X-Real-IP";

    private ClientIp() {
    }

    /**
     * 是否为可直接落库的纯 IP：非空、长度合法、不含端口/路径分隔符与空白。
     * <p>
     * 注意这是<b>宽松</b>判据（沿用 1.7.0 语义，不收紧以免影响既有入口）；严格字面量校验见
     * {@link #ipLiteralOrNull(String)}。
     */
    public static boolean isValid(String ip) {
        return ip != null && !ip.isBlank() && ip.length() <= MAX_LENGTH
                && ip.indexOf('/') < 0 && ip.chars().noneMatch(Character::isWhitespace);
    }

    /**
     * 非法值归一为 null（"IP 可空"的场景使用，例如断言里插件取不到真 IP 时）
     */
    public static String normalize(String ip) {
        return isValid(ip) ? ip : null;
    }

    /**
     * 解析本次请求的客户端 IP（安全默认：不信任转发头）。
     * <p>
     * 规则（与红队修复要求逐条对应）：
     * <ol>
     *     <li>对端地址不在 {@code trustedProxies} → <b>忽略</b> X-Forwarded-For / X-Real-IP，直接返回对端；</li>
     *     <li>对端在受信列表 → 先解析 X-Forwarded-For：从右往左取第一个"不在受信列表且语法合法"的 IP
     *         （右侧是最近一跳，左侧可能是客户端伪造的填充值）；</li>
     *     <li>X-Forwarded-For 缺失/没有合法项 → 再看 X-Real-IP（同样要求语法合法）；</li>
     *     <li>都没有 → 对端地址。</li>
     * </ol>
     *
     * @param remoteIp       连接对端地址（{@code Context.remoteIp()}，不是 {@code realIp()}）
     * @param forwardedFor   X-Forwarded-For 原始值，可为空
     * @param realIpHeader   X-Real-IP 原始值，可为空
     * @param trustedProxies 受信代理 IP 集合；null/空集表示不信任任何转发头
     * @return 合法 IP 字面量；对端不是合法 IP 时返回 null（调用方按"取不到 IP"处理）
     */
    public static String resolve(String remoteIp, String forwardedFor, String realIpHeader, Set<String> trustedProxies) {
        // 对端可能是带 zone-id 的 IPv6 链路本地地址（如 fe80::1%eth0）；zone 不参与限流维度，剥掉
        String peer = ipLiteralOrNull(stripZoneId(remoteIp));
        if (peer == null) return null;
        if (!isTrusted(peer, trustedProxies)) return peer;
        String fromForwardedFor = resolveForwardedFor(forwardedFor, trustedProxies);
        if (fromForwardedFor != null) return fromForwardedFor;
        String fromRealIp = ipLiteralOrNull(realIpHeader);
        return fromRealIp != null ? fromRealIp : peer;
    }

    /**
     * 解析受信代理配置：逗号分隔的 IP 字面量；空白项与非法项被丢弃，结果小写规范化
     */
    public static Set<String> parseTrustedProxies(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        Set<String> result = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String literal = ipLiteralOrNull(part);
            if (literal != null) result.add(literal);
        }
        return Set.copyOf(result);
    }

    /**
     * 严格校验 IP 字面量并返回小写规范形式；非法/主机名/带端口/带 CIDR 均返回 null。
     * <p>
     * 只做字符级解析，<b>不调用</b> {@code InetAddress.getByName}，因此永远不会触发 DNS
     * （否则 XFF 里的 {@code evil.example.com} 会变成一次可观测的 DNS 查询）。
     */
    public static String ipLiteralOrNull(String raw) {
        if (raw == null) return null;
        String value = raw.trim();
        if (value.isEmpty() || value.length() > MAX_LENGTH) return null;
        // IPv6 zone-id（fe80::1%eth0）不作为限流键，直接拒绝；客户端头里也不应出现
        if (value.indexOf('%') >= 0) return null;
        if (isIpv4Literal(value) || isIpv6Literal(value)) return value.toLowerCase(Locale.ROOT);
        return null;
    }

    private static String resolveForwardedFor(String forwardedFor, Set<String> trustedProxies) {
        if (forwardedFor == null || forwardedFor.isBlank()) return null;
        String[] hops = forwardedFor.split(",", -1);
        for (int i = hops.length - 1; i >= 0; i--) {
            String literal = ipLiteralOrNull(hops[i]);
            if (literal == null) continue;               // 非法项直接丢弃（"无合法项"时回退 X-Real-IP）
            if (isTrusted(literal, trustedProxies)) continue; // 右起的受信代理继续往左找
            return literal;
        }
        return null;
    }

    private static boolean isTrusted(String ip, Set<String> trustedProxies) {
        return trustedProxies != null && !trustedProxies.isEmpty() && trustedProxies.contains(ip);
    }

    private static String stripZoneId(String value) {
        if (value == null) return null;
        int zone = value.indexOf('%');
        return zone < 0 ? value : value.substring(0, zone);
    }

    /**
     * IPv4 字面量：四段十进制、0-255、拒绝前导零（避免 010 被解读成八进制）
     */
    private static boolean isIpv4Literal(String value) {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            if (part.length() > 1 && part.charAt(0) == '0') return false;
            int number = 0;
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') return false;
                number = number * 10 + (c - '0');
            }
            if (number > 255) return false;
        }
        return true;
    }

    /**
     * IPv6 字面量：最多一个 {@code ::} 压缩、每组 1-4 位十六进制、末组允许内嵌 IPv4；
     * 完整形式必须正好 8 组（内嵌 IPv4 记 2 组），压缩形式必须少于 8 组
     */
    private static boolean isIpv6Literal(String value) {
        if (value.indexOf(':') < 0) return false;
        boolean compressed = value.contains("::");
        String[] halves;
        if (compressed) {
            int first = value.indexOf("::");
            if (value.indexOf("::", first + 1) >= 0) return false;
            halves = new String[]{value.substring(0, first), value.substring(first + 2)};
        } else {
            halves = new String[]{value};
        }
        int groups = 0;
        for (int h = 0; h < halves.length; h++) {
            String half = halves[h];
            if (half.isEmpty()) continue;
            String[] parts = half.split(":", -1);
            for (int g = 0; g < parts.length; g++) {
                String part = parts[g];
                boolean last = h == halves.length - 1 && g == parts.length - 1;
                if (last && part.indexOf('.') >= 0) {
                    if (!isIpv4Literal(part)) return false;
                    groups += 2;
                    continue;
                }
                if (part.isEmpty() || part.length() > 4) return false;
                for (int i = 0; i < part.length(); i++) {
                    if (Character.digit(part.charAt(i), 16) < 0) return false;
                }
                groups++;
            }
        }
        return compressed ? groups < 8 : groups == 8;
    }
}
