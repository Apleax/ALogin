package xyz.apleax.ALogin.Util;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 客户端 IP 信任边界（红队 B#1 / A#2）：默认不信任转发头；只有对端是受信代理时才解析，
 * 且 X-Forwarded-For 从右往左取第一个"非受信且语法合法"的 IP。
 *
 * @author Apleax
 */
class ClientIpResolveTest {
    private static final Set<String> NO_TRUST = Set.of();
    private static final Set<String> TRUST_LOOPBACK = Set.of("127.0.0.1");

    // ===== 默认不信任转发头 =====

    @Test
    void untrustedPeerIgnoresForwardedHeaders() {
        // 对端不在受信列表：XFF/X-Real-IP 全被忽略（伪造这两个头拿不到新 IP）
        assertEquals("203.0.113.9", ClientIp.resolve("203.0.113.9", "1.2.3.4", "5.6.7.8", NO_TRUST));
        assertEquals("203.0.113.9", ClientIp.resolve("203.0.113.9", "1.2.3.4", "5.6.7.8", TRUST_LOOPBACK));
        assertEquals("203.0.113.9", ClientIp.resolve("203.0.113.9", "1.2.3.4", "5.6.7.8", null));
    }

    // ===== 受信代理：X-Forwarded-For 从右往左 =====

    @Test
    void trustedPeerUsesSingleValidForwardedFor() {
        assertEquals("1.2.3.4", ClientIp.resolve("127.0.0.1", "1.2.3.4", null, TRUST_LOOPBACK));
        assertEquals("1.2.3.4", ClientIp.resolve("127.0.0.1", "1.2.3.4", "9.9.9.9", TRUST_LOOPBACK));
    }

    @Test
    void trustedPeerTakesRightmostNonNullTrustedHop() {
        // 左侧 6.6.6.6 是客户端伪造的，右侧 1.2.3.4 才是最近一跳写入的真实客户端
        assertEquals("1.2.3.4", ClientIp.resolve("127.0.0.1", "6.6.6.6, 1.2.3.4", null, TRUST_LOOPBACK));
    }

    @Test
    void trustedPeerSkipsTrustedHopsFromRight() {
        Set<String> trusted = Set.of("127.0.0.1", "10.0.0.1");
        // 右起 10.0.0.1 也是本系统的受信代理，继续往左找
        assertEquals("1.2.3.4", ClientIp.resolve("127.0.0.1", "1.2.3.4, 10.0.0.1", "9.9.9.9", trusted));
    }

    @Test
    void invalidForwardedEntriesAreDiscardedAndFallBackToRealIp() {
        // 主机名/乱码项不触发 DNS，直接被丢弃
        assertEquals("1.2.3.4", ClientIp.resolve("127.0.0.1", "evil.example.com, 1.2.3.4", null, TRUST_LOOPBACK));
        // XFF 全是非法项 → 回退 X-Real-IP
        assertEquals("2.3.4.5", ClientIp.resolve("127.0.0.1", "not-an-ip, localhost", "2.3.4.5", TRUST_LOOPBACK));
        // XFF 与 X-Real-IP 都不可用 → 对端地址
        assertEquals("127.0.0.1", ClientIp.resolve("127.0.0.1", "bad", "also-bad", TRUST_LOOPBACK));
        assertEquals("127.0.0.1", ClientIp.resolve("127.0.0.1", "", "  ", TRUST_LOOPBACK));
        assertEquals("127.0.0.1", ClientIp.resolve("127.0.0.1", null, null, TRUST_LOOPBACK));
    }

    @Test
    void hostnamesAreNeverAccepted() {
        // 主机名项被丢弃 → 回退对端地址（绝不会把 example.com 当 IP 返回，也不会触发 DNS）
        assertEquals("127.0.0.1", ClientIp.resolve("127.0.0.1", "example.com, localhost", null, TRUST_LOOPBACK));
        // 对端本身不是合法 IP 字面量 → 返回 null（调用方按"取不到 IP"处理）
        assertNull(ClientIp.resolve("example.com", null, null, TRUST_LOOPBACK));
        assertNull(ClientIp.resolve(null, null, null, TRUST_LOOPBACK));
        assertNull(ClientIp.resolve("", null, null, TRUST_LOOPBACK));
    }

    // ===== IPv6 =====

    @Test
    void ipv6LiteralsAreAcceptedAndLowerCased() {
        assertEquals("2001:db8::1",
                ClientIp.resolve("::1", "2001:DB8::1", null, Set.of("::1")));
        assertEquals("2001:0db8:85a3:0000:0000:8a2e:0370:7334",
                ClientIp.resolve("127.0.0.1", "2001:0DB8:85A3:0000:0000:8A2E:0370:7334", null, TRUST_LOOPBACK));
        assertEquals("::ffff:1.2.3.4",
                ClientIp.resolve("::1", "::ffff:1.2.3.4", null, Set.of("::1")));
        assertEquals("::", ClientIp.resolve("::1", "::", null, Set.of("::1")));
    }

    @Test
    void ipv6PeerWithZoneIdIsStrippedAndMatched() {
        // 链路本地地址可能带 zone-id；zone 不参与限流维度，剥离后再做受信匹配
        assertEquals("fe80::1", ClientIp.resolve("fe80::1%eth0", null, null, Set.of("fe80::1")));
    }

    @Test
    void malformedIpLiteralsAreRejected() {
        assertNull(ClientIp.ipLiteralOrNull("1:2:3:4:5:6:7:8:9"));
        assertNull(ClientIp.ipLiteralOrNull("12345::"));
        assertNull(ClientIp.ipLiteralOrNull("1::2::3"));
        assertNull(ClientIp.ipLiteralOrNull("gggg::1"));
        assertNull(ClientIp.ipLiteralOrNull("256.1.1.1"));
        assertNull(ClientIp.ipLiteralOrNull("01.2.3.4"), "前导零有八进制歧义，必须拒绝");
        assertNull(ClientIp.ipLiteralOrNull("127.0.0.1:8080"));
        assertNull(ClientIp.ipLiteralOrNull("10.0.0.0/8"));
        assertNull(ClientIp.ipLiteralOrNull("fe80::1%eth0"));
        assertNull(ClientIp.ipLiteralOrNull(""));
        assertNull(ClientIp.ipLiteralOrNull(" "));
        // 合法字面量：空白裁掉、IPv6 小写规范化
        assertEquals("1.2.3.4", ClientIp.ipLiteralOrNull(" 1.2.3.4 "));
        assertEquals("2001:db8::abcd", ClientIp.ipLiteralOrNull("2001:DB8::ABCD"));
    }

    // ===== 受信代理配置解析 =====

    @Test
    void parsesTrustedProxyListAndDropsInvalidEntries() {
        assertEquals(Set.of("127.0.0.1", "10.0.0.1"),
                ClientIp.parseTrustedProxies(" 127.0.0.1, bad-host, 10.0.0.1 ,"));
        assertEquals(Set.of("2001:db8::1"), ClientIp.parseTrustedProxies("2001:DB8::1"));
        assertEquals(Set.of(), ClientIp.parseTrustedProxies(null));
        assertEquals(Set.of(), ClientIp.parseTrustedProxies("   "));
        assertEquals(Set.of(), ClientIp.parseTrustedProxies("example.com, 1.2.3.4:80"));
    }
}
