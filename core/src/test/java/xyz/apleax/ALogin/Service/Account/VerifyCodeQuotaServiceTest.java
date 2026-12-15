package xyz.apleax.ALogin.Service.Account;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import xyz.apleax.ALogin.Config.VerifyCodeRateLimitProperties;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B3-3：验证码发信配额服务单测（纯内存 + 显式时间参数，无需容器/数据库）。
 * <p>
 * 覆盖：默认值与回退、IP 短窗口 / IP 日窗口 / 邮箱日窗口、三种类型共用 IP 短窗口、
 * 预留-退还原语（含窗口滚动）、空 IP、并发下不超发。
 *
 * @author Apleax
 */
class VerifyCodeQuotaServiceTest {
    private static final String IP = "203.0.113.10";
    private static final long START = 1_760_000_000_000L;
    private static final long SECOND = 1_000L;
    private static final long MINUTE = 60 * SECOND;
    private static final long HOUR = 60 * MINUTE;
    private static final long DAY = 24 * HOUR;

    private TestProperties props;
    private VerifyCodeQuotaService quota;
    private long now;

    @BeforeEach
    void setUp() {
        props = new TestProperties();
        quota = new VerifyCodeQuotaService(props);
        now = START;
    }

    private static long retryAfterSeconds(ApiException e) {
        assertNotNull(e.data(), "429003 必须携带 data");
        return ((Number) ((Map<?, ?>) e.data()).get("retryAfterSeconds")).longValue();
    }

    private static ApiException assertThrottled(Executable executable) {
        ApiException e = assertThrows(ApiException.class, executable);
        assertEquals(ErrorCode.LOGIN_IP_THROTTLED, e.errorCode(), "超限必须是 429003: " + e.description());
        assertFalse(e.description().contains("%d"), "429003 文案必须已格式化: " + e.description());
        return e;
    }

    @Test
    void defaultSettingsMatchPlan() {
        VerifyCodeQuotaService.Settings settings = VerifyCodeQuotaService.from(new VerifyCodeRateLimitProperties());
        assertEquals(10, settings.perIpHour());
        assertEquals(30, settings.perIpDay());
        assertEquals(10, settings.perEmailDay());
        assertEquals(HOUR, settings.hourWindowMillis(), "window-minutes 默认 60 → 毫秒");
    }

    @Test
    void nonPositiveSettingsFallBackToDefaults() throws Exception {
        // 生产配置走静态 @Inject 字段；测试用反射写入非法值，验证 getter 的回退（结束后恢复）
        Object[] previous = new Object[4];
        String[] fields = {"perIpHour", "perIpDay", "perEmailDay", "windowMinutes"};
        try {
            for (int i = 0; i < fields.length; i++) previous[i] = readStatic(fields[i]);
            writeStatic("perIpHour", 0);
            writeStatic("perIpDay", -3);
            writeStatic("perEmailDay", 0);
            writeStatic("windowMinutes", -1);
            VerifyCodeQuotaService.Settings settings =
                    VerifyCodeQuotaService.from(new VerifyCodeRateLimitProperties());
            assertEquals(10, settings.perIpHour());
            assertEquals(30, settings.perIpDay());
            assertEquals(10, settings.perEmailDay());
            assertEquals(HOUR, settings.hourWindowMillis());
        } finally {
            for (int i = 0; i < fields.length; i++) writeStatic(fields[i], (Integer) previous[i]);
        }
    }

    private static int readStatic(String field) throws Exception {
        Field f = VerifyCodeRateLimitProperties.class.getDeclaredField(field);
        f.setAccessible(true);
        return f.getInt(null);
    }

    private static void writeStatic(String field, int value) throws Exception {
        Field f = VerifyCodeRateLimitProperties.class.getDeclaredField(field);
        f.setAccessible(true);
        f.setInt(null, value);
    }

    @Test
    void eleventhRegisterFromSameIpIsThrottledWithSecondsNotMillis() {
        for (int i = 0; i < 10; i++) {
            quota.reserve(VerifyCodeType.REGISTER, "hour" + i + "@example.com", IP, now);
        }
        ApiException e = assertThrottled(() ->
                quota.reserve(VerifyCodeType.REGISTER, "hour-overflow@example.com", IP, now));
        assertEquals(HOUR / SECOND, retryAfterSeconds(e), "11 次时短窗口还剩整小时");
        assertTrue(e.description().contains("分钟"), "429003 文案按分钟展示: " + e.description());

        // 冷却 1 秒后剩余 3599 秒（向上取整）
        now += SECOND;
        ApiException afterOneSecond = assertThrottled(() ->
                quota.reserve(VerifyCodeType.REGISTER, "hour-overflow@example.com", IP, now));
        assertEquals(3599L, retryAfterSeconds(afterOneSecond));

        // 短窗口过期后重新计数
        now = START + HOUR + 1;
        quota.reserve(VerifyCodeType.REGISTER, "hour-overflow@example.com", IP, now);
    }

    @Test
    void thirtyFirstSendFromSameIpInOneDayIsThrottledEvenAcrossHourWindows() {
        for (int batch = 0; batch < 3; batch++) {
            for (int i = 0; i < 10; i++) {
                quota.reserve(VerifyCodeType.REGISTER, "day" + batch + "-" + i + "@example.com", IP, now);
            }
            now += HOUR + 1; // 进入下一个短窗口，但仍在同一个 24h 日窗口
        }
        ApiException e = assertThrottled(() ->
                quota.reserve(VerifyCodeType.REGISTER, "day-overflow@example.com", IP, now));
        assertTrue(retryAfterSeconds(e) > HOUR / SECOND, "IP 日上限的剩余时间应超过一个短窗口");
        assertTrue(e.description().contains("分钟"));

        // 24h 日窗口过期后放开
        now = START + DAY + 1;
        quota.reserve(VerifyCodeType.REGISTER, "day-overflow@example.com", IP, now);
    }

    @Test
    void emailDailyLimitIsSharedAcrossTypesIpsAndCase() {
        for (int i = 0; i < 10; i++) {
            VerifyCodeType type = i % 2 == 0 ? VerifyCodeType.REGISTER : VerifyCodeType.RESET_PASSWORD;
            String email = i % 2 == 0 ? "Target@Example.com" : "target@example.com";
            quota.reserve(type, email, "203.0.113." + (i + 1), now);
        }
        ApiException e = assertThrottled(() ->
                quota.reserve(VerifyCodeType.RESET_PASSWORD, "TARGET@EXAMPLE.COM", "203.0.113.200", now));
        assertTrue(retryAfterSeconds(e) > HOUR / SECOND, "邮箱日上限按 24h 窗口");
        // 另一个邮箱不受影响（不同 IP 也没超短窗口）
        quota.reserve(VerifyCodeType.REGISTER, "other@example.com", "203.0.113.201", now);
        // 邮箱日窗口过期后同一邮箱恢复
        now = START + DAY + 1;
        quota.reserve(VerifyCodeType.RESET_PASSWORD, "target@example.com", "203.0.113.202", now);
    }

    @Test
    void refundRestoresReservedCounters() {
        VerifyCodeQuotaService.SendTicket ticket =
                quota.reserve(VerifyCodeType.REGISTER, "refund@example.com", IP, now);
        quota.refund(ticket, now);

        // 退还后同一 IP 仍能发满 10 封，第 11 封才超限
        for (int i = 0; i < 10; i++) {
            quota.reserve(VerifyCodeType.REGISTER, "refund-" + i + "@example.com", IP, now);
        }
        assertThrottled(() -> quota.reserve(VerifyCodeType.REGISTER, "refund-11@example.com", IP, now));
    }

    @Test
    void refundAfterWindowRollDoesNotDecrementNewWindow() {
        VerifyCodeQuotaService.SendTicket ticket =
                quota.reserve(VerifyCodeType.REGISTER, "roll@example.com", IP, now);
        long rolled = START + HOUR + 1;
        // 新短窗口先发 1 封，建立新窗口计数
        quota.reserve(VerifyCodeType.REGISTER, "roll-new@example.com", IP, rolled);
        // 旧凭据退还不得扣掉新窗口的计数
        quota.refund(ticket, rolled);

        for (int i = 0; i < 9; i++) {
            quota.reserve(VerifyCodeType.REGISTER, "roll-" + i + "@example.com", IP, rolled);
        }
        assertThrottled(() -> quota.reserve(VerifyCodeType.REGISTER, "roll-11@example.com", IP, rolled));
    }

    @Test
    void loginTryReserveSharesHourCounterWithRegisterAndReset() {
        for (int i = 0; i < 5; i++) {
            quota.reserve(VerifyCodeType.REGISTER, "mix" + i + "@example.com", IP, now);
        }
        for (int i = 0; i < 5; i++) {
            assertTrue(quota.tryReserve(VerifyCodeType.LOGIN, "login" + i + "@example.com", IP, now).allowed(),
                    "三种类型合计未到 10 次时登录发信应被允许");
        }
        VerifyCodeQuotaService.Reservation blocked =
                quota.tryReserve(VerifyCodeType.LOGIN, "login-overflow@example.com", IP, now);
        assertFalse(blocked.allowed(), "三种类型合计到 10 次后登录发信必须被拦截");
        assertTrue(blocked.retryAfterMillis() > 0 && blocked.retryAfterMillis() <= HOUR);
        // Register / ResetPassword 与 Login 共用同一短窗口计数器
        assertThrottled(() -> quota.reserve(VerifyCodeType.REGISTER, "mix-overflow@example.com", IP, now));
        assertThrottled(() -> quota.reserve(VerifyCodeType.RESET_PASSWORD, "mix-overflow@example.com", IP, now));
    }

    @Test
    void refundedLoginReservationFreesSharedSlotsAgain() {
        VerifyCodeQuotaService.Reservation reservation =
                quota.tryReserve(VerifyCodeType.LOGIN, "login@example.com", IP, now);
        assertTrue(reservation.allowed());
        quota.refund(reservation.ticket(), now);

        for (int i = 0; i < 10; i++) {
            assertTrue(quota.tryReserve(VerifyCodeType.LOGIN, "login-" + i + "@example.com", IP, now).allowed());
        }
        assertFalse(quota.tryReserve(VerifyCodeType.LOGIN, "login-11@example.com", IP, now).allowed());
    }

    @Test
    void loginConsumesSharedEmailDayWithResetPassword() {
        // 同一邮箱先被 ResetPassword 发满 10 封（不同 IP），再走 Login → 必须被共享邮箱日上限拦截
        String email = "shared@example.com";
        for (int i = 0; i < 10; i++) {
            quota.reserve(VerifyCodeType.RESET_PASSWORD, email, "198.51.100." + (i + 1), now);
        }
        VerifyCodeQuotaService.Reservation blocked =
                quota.tryReserve(VerifyCodeType.LOGIN, "SHARED@example.com", "198.51.100.200", now);
        assertFalse(blocked.allowed(), "Login 必须与 ResetPassword 共用每邮箱日上限（大小写归一）");
        assertTrue(blocked.retryAfterMillis() > HOUR, "邮箱日上限的剩余应跨过短窗口");
        // 其它邮箱不受影响
        assertTrue(quota.tryReserve(VerifyCodeType.LOGIN, "other-shared@example.com", "198.51.100.201", now).allowed());
        // 邮箱日窗口过期后恢复
        now = START + DAY + 1;
        assertTrue(quota.tryReserve(VerifyCodeType.LOGIN, email, "198.51.100.202", now).allowed());
    }

    @Test
    void loginConsumesSharedIpDayWithRegister() {
        // 3 个短窗口 ×10 封 Register 把 IP 日计数打满 30，再走 Login → 被共享 IP 日上限拦截
        for (int batch = 0; batch < 3; batch++) {
            for (int i = 0; i < 10; i++) {
                quota.reserve(VerifyCodeType.REGISTER, "ipday-" + batch + "-" + i + "@example.com", IP, now);
            }
            now += HOUR + 1;
        }
        VerifyCodeQuotaService.Reservation blocked =
                quota.tryReserve(VerifyCodeType.LOGIN, "login-ipday@example.com", IP, now);
        assertFalse(blocked.allowed(), "Login 必须与 Register 共用每 IP 日上限");
        assertTrue(blocked.retryAfterMillis() > HOUR, "IP 日上限的剩余应跨过短窗口");
        assertThrottled(() -> quota.reserve(VerifyCodeType.REGISTER, "ipday-over@example.com", IP, now));
        // 其它 IP 不受影响
        assertTrue(quota.tryReserve(VerifyCodeType.LOGIN, "login-ipday@example.com", "203.0.113.250", now).allowed());
    }

    @Test
    void nullIpSkipsIpDimensionsButEmailDailyLimitStillApplies() {
        for (int i = 0; i < 10; i++) {
            quota.reserve(VerifyCodeType.REGISTER, "no-ip@example.com", null, now);
        }
        ApiException e = assertThrottled(() ->
                quota.reserve(VerifyCodeType.REGISTER, "no-ip@example.com", "   ", now));
        assertTrue(retryAfterSeconds(e) > HOUR / SECOND, "空 IP 时仍按邮箱日窗口拦截");
        // 未按 IP 计数：另一个邮箱不因“同一空 IP”被拦
        quota.reserve(VerifyCodeType.REGISTER, "no-ip-other@example.com", null, now);
        // 空 IP 的登录发信不占 IP 维度，但仍计邮箱日
        assertTrue(quota.tryReserve(VerifyCodeType.LOGIN, "no-ip-login@example.com", null, now).allowed());
    }

    @Test
    void concurrentReservesFromSameIpNeverExceedHourLimit() throws Exception {
        int threads = 24;
        long at = now;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        quota.reserve(VerifyCodeType.REGISTER, "concurrent-" + index + "@example.com", IP, at);
                        return true;
                    } catch (ApiException e) {
                        assertEquals(ErrorCode.LOGIN_IP_THROTTLED, e.errorCode());
                        return false;
                    }
                }));
            }
            start.countDown();
            int allowed = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(30, TimeUnit.SECONDS)) allowed++;
            }
            assertEquals(10, allowed, "24 个并发请求里只能有 10 个拿到同一 IP 的短窗口配额");
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 绕过静态注入配置的测试属性
     */
    private static final class TestProperties extends VerifyCodeRateLimitProperties {
        int perIpHour = 10;
        int perIpDay = 30;
        int perEmailDay = 10;
        int windowMinutes = 60;

        @Override
        public int perIpHour() {
            return perIpHour;
        }

        @Override
        public int perIpDay() {
            return perIpDay;
        }

        @Override
        public int perEmailDay() {
            return perEmailDay;
        }

        @Override
        public int windowMinutes() {
            return windowMinutes;
        }
    }
}
