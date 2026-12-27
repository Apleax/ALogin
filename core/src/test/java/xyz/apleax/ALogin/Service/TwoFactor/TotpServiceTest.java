package xyz.apleax.ALogin.Service.TwoFactor;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TOTP 标准向量、时钟窗口、格式和单次消费边界。
 */
class TotpServiceTest {
    /** RFC 6238 SHA1 测试密钥 ASCII "12345678901234567890" 的 Base32。 */
    private static final String RFC_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    @Test
    void rfc6238Sha1VectorsTruncatedToSixDigits() {
        TotpService service = TotpService.forTest(fixed(0));
        // RFC 6238 附录 B 的 8 位结果取低 6 位（本产品固定 6 位）。
        assertEquals("287082", service.codeAt(RFC_SECRET, 59 / 30));
        assertEquals("081804", service.codeAt(RFC_SECRET, 1111111109L / 30));
        assertEquals("050471", service.codeAt(RFC_SECRET, 1111111111L / 30));
        assertEquals("005924", service.codeAt(RFC_SECRET, 1234567890L / 30));
        assertEquals("279037", service.codeAt(RFC_SECRET, 2000000000L / 30));
        assertEquals("353130", service.codeAt(RFC_SECRET, 20000000000L / 30));
    }

    @Test
    void acceptsCurrentAndAdjacentWindowsButRejectsOutsideEachSide() {
        long now = 1_700_000_010L;
        TotpService service = TotpService.forTest(fixed(now));
        long current = now / 30;
        assertEquals(OptionalLong.of(current + 1), service.verify(RFC_SECRET, service.codeAt(RFC_SECRET, current + 1), -1));
        assertEquals(OptionalLong.of(current), service.verify(RFC_SECRET, service.codeAt(RFC_SECRET, current), -1));
        assertEquals(OptionalLong.of(current - 1), service.verify(RFC_SECRET, service.codeAt(RFC_SECRET, current - 1), -1));
        assertTrue(service.verify(RFC_SECRET, service.codeAt(RFC_SECRET, current + 2), -1).isEmpty());
        assertTrue(service.verify(RFC_SECRET, service.codeAt(RFC_SECRET, current - 2), -1).isEmpty());
    }

    @Test
    void monotonicStepRejectsReplayOfSameOrOlderCode() {
        long now = 1_700_000_010L;
        TotpService service = TotpService.forTest(fixed(now));
        long current = now / 30;
        long older = current - 1;
        long matched = service.verify(RFC_SECRET, service.codeAt(RFC_SECRET, older), -1).orElseThrow();
        assertEquals(older, matched);
        assertTrue(service.verify(RFC_SECRET, service.codeAt(RFC_SECRET, older), matched).isEmpty(),
                "同一时间步的码只能消费一次");
        assertTrue(service.verify(RFC_SECRET, service.codeAt(RFC_SECRET, older - 1), matched).isEmpty(),
                "已消费更新时间步后，更旧窗口不得回退接受");
        assertEquals(OptionalLong.of(current), service.verify(RFC_SECRET, service.codeAt(RFC_SECRET, current), matched));
    }

    @Test
    void rejectsMalformedCodesAndGeneratesDistinctTwentyByteSecrets() {
        TotpService service = TotpService.forTest(fixed(1_700_000_000L));
        long current = service.currentStep();
        String valid = service.codeAt(RFC_SECRET, current);
        for (String bad : new String[]{null, "", "12345", "1234567", "12a456", "１２３４５６", valid + " "}) {
            if ((valid + " ").equals(bad)) {
                assertTrue(service.verify(RFC_SECRET, bad, -1).isPresent(), "仅允许首尾空白归一后仍是 6 位数字");
            } else {
                assertTrue(service.verify(RFC_SECRET, bad, -1).isEmpty(), "非法格式应拒绝: " + bad);
            }
        }
        String first = service.newSecret();
        String second = service.newSecret();
        assertFalse(first.equals(second));
        assertEquals(32, first.length(), "20 字节 Base32 无填充 = 32 字符");
        assertEquals(OptionalLong.of(current), service.verify(first, service.codeAt(first, current), -1));
    }

    @Test
    void otpauthUriDeclaresParametersAndEncodesLabels() {
        TotpService service = TotpService.forTest(fixed(0));
        String uri = service.otpauthUri("琴 服", "player+a@example.com", "ABC234");
        assertTrue(uri.startsWith("otpauth://totp/"));
        assertTrue(uri.contains("issuer=%E7%90%B4+%E6%9C%8D") || uri.contains("issuer=%E7%90%B4%20%E6%9C%8D"));
        assertTrue(uri.contains("secret=ABC234"));
        assertTrue(uri.contains("algorithm=SHA1&digits=6&period=30"));
        assertFalse(uri.contains("player+a@example.com"), "账号标签必须 URL 编码");
    }

    private static Clock fixed(long epochSeconds) {
        return Clock.fixed(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC);
    }
}
