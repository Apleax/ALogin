package xyz.apleax.ALogin.Service.Account;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import xyz.apleax.ALogin.Config.LoginThrottleProperties;
import xyz.apleax.ALogin.Config.VerifyCodeRateLimitProperties;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.LoginThrottlePO;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;
import xyz.apleax.ALogin.SQL.Mapper.LoginThrottleMapper;
import xyz.apleax.ALogin.SQL.Service.Impl.ILoginThrottleServiceImpl;
import xyz.apleax.ALogin.Util.RandomStringUtils;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 登录限流状态机：真实 H2（MySQL 模式）+ MyBatis-Plus 真实 SQL，时钟可注入，
 * 覆盖规格 §8.1 的 #2/#3/#4/#6/#7/#8/#9/#10/#13/#14 与 §3.4 的冷却/日上限。
 * <p>
 * 并发用例每个线程各持一个 SqlSession（MyBatis session 非线程安全），共享 Caffeine 缓存与假时钟，
 * 与生产"多请求并发打同一行"的形态一致。
 *
 * @author Apleax
 */
class LoginThrottleServiceTest {
    private static final String IP = "203.0.113.7";
    private static final long MINUTE = 60_000L;
    private static final long SECOND = 1_000L;
    private static final long START = 1_760_000_000_000L;
    private static final AtomicInteger DB_SEQ = new AtomicInteger();

    private final AtomicLong now = new AtomicLong(START);
    private final AtomicInteger mailCount = new AtomicInteger();
    private final List<String> sentCodes = Collections.synchronizedList(new ArrayList<>());
    private final List<String> sentEmails = Collections.synchronizedList(new ArrayList<>());
    private TestProperties props;
    private TestDb db;
    private LoadingCache<String, AccountPO> accountCache;
    private Cache<String, IpThrottleState> ipThrottleCache;
    private Cache<String, IpSendQuota> ipSendQuotaCache;
    private LoadingCache<VerifyCodeKey, VerifyCodePOJO> verifyCodeCache;
    private VerifyCodeQuotaService verifyCodeQuotaService;
    private LoginThrottleService throttle;

    /**
     * 时间推进辅助
     */
    private static long minutes(int value) {
        return value * MINUTE;
    }

    private static long seconds(int value) {
        return value * SECOND;
    }

    private static Long longOf(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(ApiException e) {
        return (Map<String, Object>) e.data();
    }

    private static ApiException assertApiError(ErrorCode expected, Executable executable) {
        ApiException e = assertThrows(ApiException.class, executable);
        assertEquals(expected, e.errorCode(), "错误码不符: " + e.description());
        return e;
    }

    @BeforeEach
    void setUp() {
        now.set(START);
        mailCount.set(0);
        sentCodes.clear();
        sentEmails.clear();
        props = new TestProperties();
        db = new TestDb("throttle_" + DB_SEQ.incrementAndGet());
        accountCache = Caffeine.newBuilder().maximumSize(64).build(account -> {
            AccountPO po = new AccountPO();
            po.setAccount(account);
            po.setEmail(account + "@example.com");
            return po;
        });
        ipThrottleCache = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(10)).build();
        ipSendQuotaCache = Caffeine.newBuilder().expireAfterWrite(Duration.ofHours(24)).build();
        verifyCodeCache = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(30))
                .build(key -> new VerifyCodePOJO(RandomStringUtils.generateLowerUpper(4), null));
        verifyCodeQuotaService = new VerifyCodeQuotaService(new VerifyCodeRateLimitProperties());
        throttle = newService();
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    /**
     * 每个线程/用例一个 IService 实例（各自 SqlSession），共享缓存、时钟与邮件计数器
     */
    private LoginThrottleService newService() {
        return buildService(db.mapper());
    }

    private LoginThrottleService newService(TestDb database) {
        return buildService(database.mapper());
    }

    private LoginThrottleService buildService(LoginThrottleMapper mapper) {
        ILoginThrottleServiceImpl service = new ILoginThrottleServiceImpl();
        service.setBaseMapper(mapper);
        LoginThrottleService result = new LoginThrottleService(service, props, accountCache,
                ipThrottleCache, ipSendQuotaCache, verifyCodeCache, verifyCodeQuotaService);
        result.setClock(now::get);
        result.setVerifyCodeSender((email, code) -> {
            mailCount.incrementAndGet();
            sentCodes.add(code);
            sentEmails.add(email);
            return true;
        });
        return result;
    }

    /**
     * 构造一个"markChallengeVerified 恒返回 0 行"的服务（模拟并发解锁/锁定导致的 DB 宽限写入失败），
     * 其余 SQL 委托真实 mapper。
     */
    private LoginThrottleService newServiceFailingMarkVerified() {
        LoginThrottleMapper real = db.mapper();
        LoginThrottleMapper proxy = (LoginThrottleMapper) java.lang.reflect.Proxy.newProxyInstance(
                LoginThrottleMapper.class.getClassLoader(),
                new Class<?>[]{LoginThrottleMapper.class},
                (object, method, args) -> {
                    if ("markChallengeVerified".equals(method.getName())) return 0;
                    try {
                        return method.invoke(real, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        return buildService(proxy);
    }

    private LoginThrottlePO row(String account) {
        try (SqlSession session = db.factory.openSession(true)) {
            return session.getMapper(LoginThrottleMapper.class).selectOne(
                    new LambdaQueryWrapper<LoginThrottlePO>().eq(LoginThrottlePO::getAccount, account));
        }
    }

    private int rowCount() {
        try (SqlSession session = db.factory.openSession(true)) {
            return session.getMapper(LoginThrottleMapper.class).selectCount(null).intValue();
        }
    }

    /**
     * 测试内直接改库：构造单线程流程达不到的状态（例如"上一轮遗留 challenge_sent_at"）
     */
    private void exec(String sql) {
        try (SqlSession session = db.factory.openSession(true)) {
            session.getConnection().createStatement().execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("测试 SQL 执行失败：" + sql, e);
        }
    }

    private ApiException fail(String account) {
        return assertApiError(ErrorCode.CREDENTIAL_MISMATCH,
                () -> throttle.recordPasswordFailure(account, LoginDevice.WEB_PC, IP, AccountType.EMAIL));
    }

    /**
     * 只认识一个账号的账号缓存（用于验证"挑战态以存储邮箱为准"，其他账号查不到时返回 null）
     */
    private static LoadingCache<String, AccountPO> singleAccountCache(String account, String email) {
        return Caffeine.newBuilder().maximumSize(16).build(key -> {
            if (!account.equals(key)) return null;
            AccountPO po = new AccountPO();
            po.setAccount(key);
            po.setEmail(email);
            return po;
        });
    }

    private ApiException failGame(String account) {
        return assertApiError(ErrorCode.CREDENTIAL_MISMATCH,
                () -> throttle.recordPasswordFailure(account, LoginDevice.GAME, IP));
    }

    /**
     * 3 次密码错误 → 挑战态（并自动发第 1 封信）
     */
    private void enterChallenge(String account) {
        fail(account);
        fail(account);
        assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure(account, LoginDevice.WEB_PC, IP, AccountType.EMAIL));
    }

    private String codeOf(String account) {
        return codeOfEmail(account + "@example.com");
    }

    private String codeOfEmail(String email) {
        return verifyCodeCache.get(new VerifyCodeKey(email, VerifyCodeType.LOGIN)).getVerifyCode();
    }

    private void enterGrace(String account) {
        enterChallenge(account);
        throttle.recordChallengeVerified(account, account + "@example.com", codeOf(account));
    }

    // ────────────────────────────── §8.1 #2/#3 ──────────────────────────────

    @Test
    void firstTwoFailuresReturn401005AndThirdEntersChallengeWithOneMail() {
        fail("u1");
        assertEquals(1, row("u1").getFailCount());
        assertFalse(row("u1").getChallengeRequired());
        assertEquals(0, mailCount.get());

        fail("u1");
        assertEquals(2, row("u1").getFailCount());
        assertEquals(0, mailCount.get());

        ApiException challenge = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure("u1", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        LoginThrottlePO row = row("u1");
        assertEquals(3, row.getFailCount());
        assertTrue(row.getChallengeRequired(), "第 3 次失败必须进入挑战态");
        assertEquals(1, mailCount.get(), "第 3 次失败必须自动发一封信");

        Map<String, Object> data = dataOf(challenge);
        assertEquals(Boolean.TRUE, data.get("codeSent"));
        assertEquals(60L, longOf(data.get("retryAfterSeconds")), "发信后重发冷却 60s（data 单位是秒）");
        assertEquals("u***@example.com", data.get("email"), "邮箱必须脱敏");
    }

    @Test
    void windowExpiresAndCountingRestartsFromOne() {
        fail("u2");
        assertEquals(1, row("u2").getFailCount());

        // 超过 30 分钟窗口：失败计数从 1 重新开始，不应直接进挑战态
        now.addAndGet(minutes(30) + 1);
        fail("u2");
        LoginThrottlePO row = row("u2");
        assertEquals(1, row.getFailCount(), "超窗后必须从 1 重新计数");
        assertEquals(now.get(), row.getWindowStart());
        assertFalse(row.getChallengeRequired());
        assertEquals(0, mailCount.get());
    }

    // ────────────────────────────── §8.1 #4 ──────────────────────────────

    @Test
    void challengeStateWithoutCodeRefusesPasswordCheckAndDoesNotCount() {
        enterChallenge("u4");
        assertEquals(3, row("u4").getFailCount());

        ApiException rejected = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.assertPasswordAttempt("u4", LoginDevice.WEB_PC, IP));
        assertEquals(Boolean.FALSE, dataOf(rejected).get("codeSent"));
        assertEquals(1, mailCount.get(), "拒绝请求不应重复发信");

        // 防御路径：调用方没先 assert 就直接记录失败，也不能计数
        assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure("u4", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        assertEquals(3, row("u4").getFailCount(), "挑战态未验证时不得累计密码失败");
    }

    // ────────────────────────────── §8.1 #6 ──────────────────────────────

    @Test
    void successDeletesRow() {
        fail("u5");
        assertNotNull(row("u5"));
        throttle.recordSuccess("u5");
        assertNull(row("u5"), "登录成功后整行删除");
    }

    // ────────────────────────────── §8.1 #7/#8/#9/#10 ──────────────────────────────

    @Test
    void verifiedCodeGrantsGraceThenSecondWrongPasswordLocksForTenMinutes() {
        enterChallenge("u6");
        throttle.recordChallengeVerified("u6", "u6@example.com", codeOf("u6"));

        fail("u6");
        assertEquals(1, row("u6").getWithCodeFailCount(), "码后第 1 次密码错误只计数不锁");

        ApiException locked = assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.recordPasswordFailure("u6", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        LoginThrottlePO row = row("u6");
        assertEquals(now.get() + minutes(10), row.getLockedUntil(), "码后第 2 次密码错误锁 10 分钟");
        assertFalse(row.getChallengeRequired(), "锁定后清挑战态");
        assertEquals(600L, longOf(dataOf(locked).get("retryAfterSeconds")));
        assertEquals("u***@example.com", dataOf(locked).get("email"));

        // 锁定期间正确密码也不能验（assert 直接 429002）
        long lockUntil = row.getLockedUntil();
        ApiException stillLocked = assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.assertPasswordAttempt("u6", LoginDevice.WEB_PC, IP));
        assertEquals(600L, longOf(dataOf(stillLocked).get("retryAfterSeconds")));

        // 锁定时间不随请求递增
        now.addAndGet(minutes(5));
        assertApiError(ErrorCode.LOGIN_LOCKED, () -> throttle.assertPasswordAttempt("u6", LoginDevice.WEB_PC, IP));
        assertEquals(lockUntil, row("u6").getLockedUntil(), "锁定截止时间不得被递增");

        // 锁定到期：整行删除，重新给 3 次机会（前 2 次仍只是 401005，不进挑战态）
        now.set(lockUntil + 1);
        throttle.assertPasswordAttempt("u6", LoginDevice.WEB_PC, IP);
        assertNull(row("u6"), "锁到期后整行删除");
        fail("u6");
        fail("u6");
        assertFalse(row("u6").getChallengeRequired(), "锁到期后重新计数，2 次失败还不应进挑战态");
        assertEquals(2, row("u6").getFailCount());
    }

    @Test
    void graceExpiresAfterTenMinutes() {
        enterGrace("u7");
        throttle.assertPasswordAttempt("u7", LoginDevice.WEB_PC, IP);

        now.addAndGet(minutes(10) + 1);
        assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.assertPasswordAttempt("u7", LoginDevice.WEB_PC, IP));
    }

    @Test
    void wrongVerifyCodeReturns404003AndDoesNotCountPasswordFailures() {
        enterChallenge("u8");
        assertApiError(ErrorCode.VERIFY_CODE_INVALID,
                () -> throttle.recordChallengeVerified("u8", "u8@example.com", "0000"));
        assertEquals(3, row("u8").getFailCount());
        assertEquals(0, row("u8").getWithCodeFailCount());
        assertEquals(1, mailCount.get());
    }

    @Test
    void verifyCodeInNonChallengeStateIsIgnored() {
        fail("u9");
        // 非挑战态出现 verify_code：忽略（不报错、不消耗、不建行）
        throttle.recordChallengeVerified("u9", "u9@example.com", "0000");
        throttle.recordChallengeVerified("u9", "u9@example.com", codeOf("u9"));
        assertEquals(1, row("u9").getFailCount());
    }

    // ────────────────────────────── §8.1 #5 码错 5 次作废 ──────────────────────────────

    @Test
    void fiveWrongCodesInvalidateTheCode() {
        enterChallenge("u10");
        String actual = codeOf("u10");
        String wrong = actual.equals("AAAA") ? "BBBB" : "AAAA";
        for (int i = 0; i < 5; i++) {
            assertApiError(ErrorCode.VERIFY_CODE_INVALID,
                    () -> throttle.recordChallengeVerified("u10", "u10@example.com", wrong));
        }
        // 第 5 次错后码已作废：拿正确码也验不过，需要重发
        assertApiError(ErrorCode.VERIFY_CODE_INVALID,
                () -> throttle.recordChallengeVerified("u10", "u10@example.com", actual));
        assertEquals(3, row("u10").getFailCount(), "码错不得计入密码失败");
        assertEquals(0, row("u10").getWithCodeFailCount());
    }

    // ────────────────────────────── §8.1 #11 重置密码解锁 ──────────────────────────────

    @Test
    void resetPasswordClearUnlocksAccountImmediately() {
        enterGrace("u11");
        fail("u11");
        assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.recordPasswordFailure("u11", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        assertApiError(ErrorCode.LOGIN_LOCKED, () -> throttle.assertPasswordAttempt("u11", LoginDevice.WEB_PC, IP));

        // T10 钩子：重置密码成功后调用 clear
        throttle.clear("u11");
        assertNull(row("u11"), "重置密码解锁后整行删除");
        throttle.assertPasswordAttempt("u11", LoginDevice.WEB_PC, IP);
        fail("u11");
        assertEquals(1, row("u11").getFailCount(), "解锁后重新计数");
    }

    // ────────────────────────────── §3.2 游戏端 ──────────────────────────────

    @Test
    void gameThirdFailureLocksDirectlyWithoutChallenge() {
        failGame("g1");
        failGame("g1");
        ApiException locked = assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.recordPasswordFailure("g1", LoginDevice.GAME, IP));
        assertEquals(600L, longOf(dataOf(locked).get("retryAfterSeconds")));
        LoginThrottlePO row = row("g1");
        assertEquals(now.get() + minutes(10), row.getLockedUntil());
        assertFalse(row.getChallengeRequired(), "游戏端第 3 次失败直接锁定，不进入挑战态");
        assertEquals(0, mailCount.get(), "游戏端锁定不发验证码");
    }

    @Test
    void gameIsRefusedWhileAccountIsInChallengeState() {
        enterChallenge("g2");
        assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.assertPasswordAttempt("g2", LoginDevice.GAME, IP));
        assertEquals(3, row("g2").getFailCount(), "挑战态拒绝时不得计数");
    }

    // ────────────────────────────── B5 三键：web_mobile 必须走原 WEB 分支，不得被当成游戏端 ──────────────────────────────

    @Test
    void webMobileThirdFailureEntersChallengeInsteadOfGameDirectLock() {
        assertApiError(ErrorCode.CREDENTIAL_MISMATCH,
                () -> throttle.recordPasswordFailure("m1", LoginDevice.WEB_MOBILE, IP, AccountType.EMAIL));
        assertApiError(ErrorCode.CREDENTIAL_MISMATCH,
                () -> throttle.recordPasswordFailure("m1", LoginDevice.WEB_MOBILE, IP, AccountType.EMAIL));
        // 第 3 次：网页端进入邮箱挑战（401012），而不是游戏端的直接锁定（429002）
        assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure("m1", LoginDevice.WEB_MOBILE, IP, AccountType.EMAIL));
        LoginThrottlePO row = row("m1");
        assertTrue(row.getChallengeRequired(), "web_mobile 第 3 次失败应进入挑战态");
        assertNull(row.getLockedUntil(), "web_mobile 不得按游戏端直接锁定");
        assertEquals(1, mailCount.get(), "进入挑战态应自动发一封验证码邮件");
        // 挑战态且无宽限：web_mobile 也按网页端规则被 401012 拦截，不验密
        assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.assertPasswordAttempt("m1", LoginDevice.WEB_MOBILE, IP));
    }

    @Test
    void webMobileInGraceUsesWebPasswordAttemptAndCodeFailureLock() {
        enterGrace("m2");
        // 宽限期内 web_mobile 允许进入验密（若被误判为游戏端这里会抛 401012）
        throttle.assertPasswordAttempt("m2", LoginDevice.WEB_MOBILE, IP);
        // 宽限期后的密码失败按"验证码通过后再错 2 次锁定"的网页规则：第一次 401005，第二次 429002
        assertApiError(ErrorCode.CREDENTIAL_MISMATCH,
                () -> throttle.recordPasswordFailure("m2", LoginDevice.WEB_MOBILE, IP, AccountType.EMAIL));
        assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.recordPasswordFailure("m2", LoginDevice.WEB_MOBILE, IP, AccountType.EMAIL));
        assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.assertPasswordAttempt("m2", LoginDevice.WEB_MOBILE, IP));
    }

    // ────────────────────────────── §8.1 #13 IP 冷却 ──────────────────────────────

    @Test
    void tenFailuresFromSameIpCoolDownForFiveMinutesWithoutLockingAccounts() {
        for (int i = 0; i < 10; i++) fail("ipacct" + i);

        ApiException throttled = assertApiError(ErrorCode.LOGIN_IP_THROTTLED,
                () -> throttle.assertPasswordAttempt("ipacct0", LoginDevice.WEB_PC, IP));
        assertEquals(300L, longOf(dataOf(throttled).get("retryAfterSeconds")));

        LoginThrottlePO first = row("ipacct0");
        assertNull(first.getLockedUntil(), "IP 冷却不得写账号锁定");
        assertEquals(1, first.getFailCount(), "IP 冷却不得改动账号计数");

        // 冷却只影响该 IP；且冷却期间即使账号没锁也挡住
        throttle.assertPasswordAttempt("ipacct0", LoginDevice.WEB_PC, "198.51.100.9");

        // 5 分钟后自动解除
        now.addAndGet(minutes(5) + 1);
        throttle.assertPasswordAttempt("ipacct0", LoginDevice.WEB_PC, IP);
    }

    // ────────────────────────────── §8.1 #14 并发 ──────────────────────────────

    @Test
    void concurrentTenFailuresSendExactlyOneMailAndLoseNoCount() throws Exception {
        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ErrorCode>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                // 每线程独立 SqlSession + 独立 IService，共享缓存/时钟/邮件计数
                LoginThrottleService service = newService(db);
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        // 真实登录在 assertPasswordAttempt 准入后才验密并记录；并发中其他请求已进入挑战态也不能丢掉在途失败。
                        service.recordAdmittedPasswordFailure("c1", LoginDevice.WEB_PC, IP, AccountType.EMAIL);
                        return ErrorCode.SUCCEED;
                    } catch (ApiException e) {
                        return e.errorCode();
                    }
                }));
            }
            start.countDown();
            int challengeResponses = 0;
            for (Future<ErrorCode> future : futures) {
                ErrorCode code = future.get(30, TimeUnit.SECONDS);
                if (code == ErrorCode.LOGIN_CHALLENGE_REQUIRED) challengeResponses++;
                else assertEquals(ErrorCode.CREDENTIAL_MISMATCH, code);
            }
            assertTrue(challengeResponses >= 1, "并发中至少一个请求应触发挑战态");

            LoginThrottlePO row = row("c1");
            assertEquals(10, row.getFailCount(), "10 次失败必须全部计入，不能丢计数");
            assertTrue(row.getChallengeRequired(), "终态必须是挑战态");
            assertNull(row.getLockedUntil(), "网页端 10 次窗口失败不应直接锁定");
            assertEquals(1, mailCount.get(), "同一账号只允许发一封信");
            assertEquals(1, row.getSendCount(), "日发送计数应正好是 1");
        } finally {
            pool.shutdownNow();
        }
    }

    // ────────────────────────────── §3.4 重发冷却 / 日上限 ──────────────────────────────

    @Test
    void resendRequiresSixtySecondCooldownThenHitsDailyLimit() {
        props.dailyLimitPerAccount = 3;
        throttle = newService();

        enterChallenge("r1");
        assertEquals(1, mailCount.get());

        ApiException cooldown = assertApiError(ErrorCode.VERIFY_CODE_FREQUENT,
                () -> throttle.issueChallenge("r1", "r1@example.com", IP));
        assertEquals(60L, longOf(cooldown.data()), "429001 的 data 是剩余秒（沿用既有约定）");

        now.addAndGet(seconds(60) + 1);
        assertTrue(throttle.issueChallenge("r1", "r1@example.com", IP));
        assertEquals(2, mailCount.get());

        now.addAndGet(seconds(60) + 1);
        assertTrue(throttle.issueChallenge("r1", "r1@example.com", IP));
        assertEquals(3, mailCount.get());

        now.addAndGet(seconds(60) + 1);
        ApiException daily = assertApiError(ErrorCode.LOGIN_IP_THROTTLED,
                () -> throttle.issueChallenge("r1", "r1@example.com", IP));
        assertTrue(longOf(dataOf(daily).get("retryAfterSeconds")) > 0, "超日限返回窗口剩余秒");
        assertEquals(3, mailCount.get(), "超日限后不得再发信");
    }

    @Test
    void resendOnNonChallengeAccountReturns401012() {
        fail("r2");
        ApiException rejected = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.issueChallenge("r2", "r2@example.com", IP));
        assertEquals(Boolean.FALSE, dataOf(rejected).get("codeSent"));
        assertEquals(0L, longOf(dataOf(rejected).get("retryAfterSeconds")), "非挑战态没有冷却，剩余 0 秒");
        assertEquals(0, mailCount.get());
    }

    // ────────────── B3-3：三种 VerifyCode 类型共用的 IP 短窗口发信配额 ──────────────

    @Test
    void eleventhLoginMailFromSameIpIsBlockedBySharedHourQuota() {
        // 10 个账号依次进入挑战态 = 同一 IP 自动发信 10 封，正好占满默认短窗口（10/h）
        for (int i = 0; i < 10; i++) {
            enterChallenge("hq" + i);
        }
        assertEquals(10, mailCount.get());

        // 第 11 个账号：仍进入挑战态，但自动发信被短窗口拦截 → 401012 codeSent=false
        fail("hq10");
        fail("hq10");
        ApiException challenge = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure("hq10", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        Map<String, Object> data = dataOf(challenge);
        assertEquals(Boolean.FALSE, data.get("codeSent"), "短窗口配额用尽后自动发信不得送出");
        long retry = longOf(data.get("retryAfterSeconds"));
        assertTrue(retry > 3_500 && retry <= 3_600, "短窗口剩余秒应在 (3500,3600]：" + retry);
        assertTrue(row("hq10").getChallengeRequired(), "自动发信被拦截仍要进入挑战态");
        assertEquals(0, row("hq10").getSendCount(), "被拦截的自动发信不得消耗账号日上限");
        assertEquals(10, mailCount.get(), "第 11 封登录验证码不得发出");

        // 显式重发同样被拦截 → 429003（data.retryAfterSeconds，不能是毫秒）
        ApiException explicit = assertApiError(ErrorCode.LOGIN_IP_THROTTLED,
                () -> throttle.issueChallenge("hq10", "hq10@example.com", IP));
        assertEquals(3_600L, longOf(dataOf(explicit).get("retryAfterSeconds")));

        // 短窗口过期后恢复
        now.addAndGet(minutes(60) + 1);
        assertTrue(throttle.issueChallenge("hq10", "hq10@example.com", IP));
        assertEquals(11, mailCount.get());
    }

    // ────────────── B3-2：未知账号只计 IP 维度、不建行/不挑战/不发信 ──────────────

    @Test
    void unknownAccountFailuresOnlyCountIpAndCreateNoRow() {
        for (int i = 0; i < 10; i++) {
            throttle.recordUnknownAccountFailure(IP);
        }
        assertEquals(0, rowCount(), "未知账号不得创建 login_throttle 行（不触发挑战/锁定）");
        assertEquals(0, mailCount.get(), "未知账号不得发信");

        // 第 11 次 → 与已知账号一致地进入 IP 冷却 429003
        ApiException throttled = assertApiError(ErrorCode.LOGIN_IP_THROTTLED,
                () -> throttle.recordUnknownAccountFailure(IP));
        assertEquals(300L, longOf(dataOf(throttled).get("retryAfterSeconds")));
        assertEquals(0, rowCount());

        // 冷却只影响该 IP：其它 IP 仍可记录
        throttle.recordUnknownAccountFailure("198.51.100.77");
    }

    @Test
    void unknownAccountFailureIsNoOpWhenDisabledOrBlankIp() {
        props.enabled = false;
        throttle = newService();
        for (int i = 0; i < 20; i++) {
            throttle.recordUnknownAccountFailure(IP); // 关闭开关：不抛错、不计数
        }
        assertEquals(0, rowCount());

        props.enabled = true;
        throttle = newService();
        throttle.recordUnknownAccountFailure(null);
        throttle.recordUnknownAccountFailure("   ");
        for (int i = 0; i < 10; i++) throttle.recordUnknownAccountFailure(IP);
        assertApiError(ErrorCode.LOGIN_IP_THROTTLED, () -> throttle.recordUnknownAccountFailure(IP));
    }

    @Test
    void cooldownRejectedResendReleasesSharedHourQuota() {
        enterChallenge("rq0"); // 1 封，短窗口计数 1
        for (int i = 0; i < 9; i++) {
            assertApiError(ErrorCode.VERIFY_CODE_FREQUENT,
                    () -> throttle.issueChallenge("rq0", "rq0@example.com", IP));
        }
        assertEquals(1, mailCount.get(), "60s 冷却拒绝不得发信");

        // 若 9 次 429001 各占 1 个短窗口名额，下面第 9 个新账号就会被拦；实测应能再发 9 封
        for (int i = 0; i < 9; i++) {
            enterChallenge("rq" + (i + 1));
        }
        assertEquals(10, mailCount.get(), "429001 拒绝必须退还短窗口配额");

        fail("rq10");
        fail("rq10");
        ApiException blocked = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure("rq10", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        assertEquals(Boolean.FALSE, dataOf(blocked).get("codeSent"));
        assertEquals(10, mailCount.get());
    }

    @Test
    void loginAutoSendBlockedBySharedEmailDayQuota() {
        // 同一邮箱先被 ResetPassword 发满 10 封（不同 IP），登录自动发信必须被同一邮箱日计数器拦截
        String account = "sd1";
        String email = account + "@example.com";
        for (int i = 0; i < 10; i++) {
            verifyCodeQuotaService.reserve(VerifyCodeType.RESET_PASSWORD, email,
                    "198.51.100." + (i + 1), now.get());
        }
        fail(account);
        fail(account);
        ApiException blocked = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure(account, LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        Map<String, Object> data = dataOf(blocked);
        assertEquals(Boolean.FALSE, data.get("codeSent"), "共享邮箱日上限用尽后自动发信不得送出");
        long retry = longOf(data.get("retryAfterSeconds"));
        assertTrue(retry > 3_600, "邮箱日上限剩余秒应跨过短窗口：" + retry);
        assertEquals(0, mailCount.get());
        assertTrue(row(account).getChallengeRequired());
        assertEquals(0, row(account).getSendCount(), "被共享配额拦截的自动发信不得消耗账号日上限");

        ApiException explicit = assertApiError(ErrorCode.LOGIN_IP_THROTTLED,
                () -> throttle.issueChallenge(account, email, IP));
        assertTrue(longOf(dataOf(explicit).get("retryAfterSeconds")) > 3_600);

        // 另一个邮箱不受影响：另一个账号自动发信仍成功
        enterChallenge("sd2");
        assertEquals(1, mailCount.get());
    }

    @Test
    void loginAutoSendBlockedBySharedIpDayQuota() {
        // 3 个短窗口 ×10 封 Register 把共享 IP 日计数打满 30，登录自动发信必须被同一计数器拦截
        for (int batch = 0; batch < 3; batch++) {
            for (int i = 0; i < 10; i++) {
                verifyCodeQuotaService.reserve(VerifyCodeType.REGISTER,
                        "ipday-" + batch + "-" + i + "@example.com", IP, now.get());
            }
            now.addAndGet(minutes(60) + 1);
        }
        fail("id1");
        fail("id1");
        ApiException blocked = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure("id1", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        assertEquals(Boolean.FALSE, dataOf(blocked).get("codeSent"));
        long retry = longOf(dataOf(blocked).get("retryAfterSeconds"));
        assertTrue(retry > 3_600, "IP 日上限剩余秒应跨过短窗口：" + retry);
        assertEquals(0, mailCount.get());
        assertEquals(0, row("id1").getSendCount());

        assertApiError(ErrorCode.LOGIN_IP_THROTTLED,
                () -> throttle.issueChallenge("id1", "id1@example.com", IP));
    }

    // ────────────────────── §5.3 重发入口：锁定优先于挑战态 ──────────────────────

    @Test
    void issueChallengeOnLockedAccountReturns429002AndDoesNotSend() {
        // 构造锁定行：验证码通过后连续 2 次密码错误 → 锁 10 分钟，锁定 SQL 同时把 challenge_required 清成 FALSE
        enterGrace("lock1");
        fail("lock1");
        assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.recordPasswordFailure("lock1", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        LoginThrottlePO locked = row("lock1");
        assertTrue(locked.getLockedUntil() > now.get());
        assertFalse(locked.getChallengeRequired(), "锁定后 challenge_required=FALSE，重发入口不能因此落到 401012");
        int mailsBefore = mailCount.get();
        assertEquals(1, locked.getSendCount());

        ApiException error = assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.issueChallenge("lock1", "lock1@example.com", IP));
        Map<String, Object> data = dataOf(error);
        assertEquals(600L, longOf(data.get("retryAfterSeconds")), "429002 的 retryAfterSeconds 仍是 600 秒");
        assertEquals("l***@example.com", data.get("email"));
        assertEquals(mailsBefore, mailCount.get(), "锁定态不得发信");
        assertEquals(1, row("lock1").getSendCount(), "锁定态不得消耗发信配额");
    }

    @Test
    void assertPasswordAttemptOnLockedAccountReturns429002WithoutCounting() {
        enterGrace("lock2");
        fail("lock2");
        assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.recordPasswordFailure("lock2", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        LoginThrottlePO before = row("lock2");
        assertEquals(3, before.getFailCount());
        int mailsBefore = mailCount.get();

        ApiException locked = assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.assertPasswordAttempt("lock2", LoginDevice.WEB_PC, IP));
        assertEquals(600L, longOf(dataOf(locked).get("retryAfterSeconds")));
        LoginThrottlePO after = row("lock2");
        assertEquals(before.getFailCount(), after.getFailCount(), "锁定态 assert 不得计数");
        assertEquals(before.getWithCodeFailCount(), after.getWithCodeFailCount());
        assertEquals(mailsBefore, mailCount.get(), "锁定态 assert 不得发信");
    }

    // ────────────────────── F1：401012 的 retryAfterSeconds 必须是秒 ──────────────────────

    @Test
    void challengeCooldownRetryAfterSecondsIsSecondsNotMillis() {
        enterChallenge("sec1");
        assertEquals(1, mailCount.get());
        // 冷却已过 1s → 剩余 59s。修复前这里会把 59000 毫秒放进 data（前端会显示约 16 小时）
        now.addAndGet(seconds(1));

        ApiException fromAssert = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.assertPasswordAttempt("sec1", LoginDevice.WEB_PC, IP));
        long assertRetry = longOf(dataOf(fromAssert).get("retryAfterSeconds"));
        assertEquals(59L, assertRetry, "ceil((60000-1000)/1000)=59 秒");
        assertTrue(assertRetry > 0 && assertRetry < 600, "401012 必须给秒；毫秒回归会 ≥1000");

        ApiException fromFailure = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure("sec1", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        assertEquals(59L, longOf(dataOf(fromFailure).get("retryAfterSeconds")), "防御分支同样必须给秒");

        ApiException cooldown = assertApiError(ErrorCode.VERIFY_CODE_FREQUENT,
                () -> throttle.issueChallenge("sec1", "sec1@example.com", IP));
        assertEquals(59L, longOf(cooldown.data()), "429001 保持裸剩余秒（既有约定）");
        assertEquals(1, mailCount.get(), "全程不得额外发信");
    }

    @Test
    void autoSendCooldownBranchAlsoReportsSeconds() {
        fail("auto1");
        fail("auto1");
        // 单线程流程达不到的状态：窗口第 2 次失败的行上带一条 1 秒前的 challenge_sent_at（并发竞态遗留形态），
        // 第 3 次失败的自动发信会被 60s 冷却挡住 → 401012 codeSent=false
        exec("UPDATE login_throttle SET challenge_sent_at = " + (now.get() - seconds(1))
                + " WHERE account = 'auto1'");

        ApiException error = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure("auto1", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        Map<String, Object> data = dataOf(error);
        assertEquals(Boolean.FALSE, data.get("codeSent"));
        assertEquals(59L, longOf(data.get("retryAfterSeconds")), "自动发信遇冷却的 401012 也必须是秒");
        assertTrue(longOf(data.get("retryAfterSeconds")) < 600);
        assertEquals(0, mailCount.get(), "冷却中不得发信");
        LoginThrottlePO row = row("auto1");
        assertEquals(3, row.getFailCount());
        assertTrue(row.getChallengeRequired());
    }

    @Test
    void sendFailureKeepsChallengeAndRefundsDailyQuota() {
        throttle.setVerifyCodeSender((email, code) -> false);

        ApiException challenge = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> {
                    fail("s1");
                    fail("s1");
                    throttle.recordPasswordFailure("s1", LoginDevice.WEB_PC, IP, AccountType.EMAIL);
                });
        assertEquals(Boolean.FALSE, dataOf(challenge).get("codeSent"));
        LoginThrottlePO row = row("s1");
        assertTrue(row.getChallengeRequired(), "发送失败仍要保持挑战态");
        assertEquals(0, row.getSendCount(), "发送失败不消耗日上限");
        assertEquals(0, mailCount.get());

        // 冷却后重发；提交失败 → 503001
        now.addAndGet(seconds(60) + 1);
        assertApiError(ErrorCode.MAIL_SEND_FAILED,
                () -> throttle.issueChallenge("s1", "s1@example.com", IP));

        // 邮件恢复后同一账号仍能正常重发
        throttle.setVerifyCodeSender((email, code) -> {
            mailCount.incrementAndGet();
            return true;
        });
        now.addAndGet(seconds(60) + 1);
        assertTrue(throttle.issueChallenge("s1", "s1@example.com", IP));
        assertEquals(1, mailCount.get());
    }

    // ────────────────────────────── 未知账号 / 总开关 ──────────────────────────────

    @Test
    void unknownAccountCreatesNoRowAndSendsNoMail() {
        throttle.assertPasswordAttempt("ghost", LoginDevice.WEB_PC, IP);
        assertFalse(throttle.isChallengeActive("ghost"));
        assertNull(row("ghost"), "未知账号不得建行");
        assertEquals(0, mailCount.get());
        assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.issueChallenge("ghost", "ghost@example.com", IP));
        assertEquals(0, mailCount.get());
    }

    @Test
    void disabledThrottleKeepsLegacyBehaviour() {
        props.enabled = false;
        throttle = newService();
        for (int i = 0; i < 5; i++) fail("d1");
        assertNull(row("d1"), "关闭时限流不得建行");
        assertEquals(0, mailCount.get());
        assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.issueChallenge("d1", "d1@example.com", IP));
    }

    @Test
    void gameDeviceUsesEmailWordingIn401005() {
        ApiException e = failGame("g3");
        assertEquals("邮箱或密码错误", e.description());
    }

    // ────────────── 红队 A#4：开关关闭时不得删除限流行（缺表环境会 500） ──────────────

    @Test
    void disabledThrottleDoesNotDeleteThrottleRowsOnSuccessOrClear() {
        props.enabled = false;
        throttle = newService();
        exec("INSERT INTO login_throttle (account, window_start, fail_count, challenge_required, "
                + "send_count, with_code_fail_count, updated_at) VALUES ('keep1', " + now.get()
                + ", 1, FALSE, 0, 0, " + now.get() + ")");
        assertNotNull(row("keep1"));

        throttle.recordSuccess("keep1");
        throttle.clear("keep1");
        assertNotNull(row("keep1"), "开关关闭时 recordSuccess/clear 不得碰库（否则缺表环境 500）");
    }

    // ────────────── 红队 A#5：挑战态统一用账号存储邮箱做码 key/收件人 ──────────────

    @Test
    void challengeEmailAlwaysUsesStoredAccountEmail() {
        String stored = "MiXed@test.local";
        accountCache = singleAccountCache("case1", stored);
        throttle = newService();

        enterChallenge("case1");
        assertEquals(1, mailCount.get());
        assertEquals(stored, sentEmails.get(0), "收件人必须是账号存储邮箱");

        // 码 key 是存储邮箱；请求邮箱的大小写变体不会生成另一份码
        assertNotNull(verifyCodeCache.getIfPresent(new VerifyCodeKey(stored, VerifyCodeType.LOGIN)));
        assertNull(verifyCodeCache.getIfPresent(new VerifyCodeKey("mixed@test.local", VerifyCodeType.LOGIN)));

        // 401012 的脱敏邮箱同样来自存储邮箱
        ApiException rejected = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.assertPasswordAttempt("case1", LoginDevice.WEB_PC, IP));
        assertEquals("M***@test.local", dataOf(rejected).get("email"));

        // 用存储邮箱的码校验；传入大小写不同的请求邮箱也应通过
        throttle.recordChallengeVerified("case1", "mixed@test.local", codeOfEmail(stored));
        throttle.assertPasswordAttempt("case1", LoginDevice.WEB_PC, IP); // 宽限内不抛
    }

    @Test
    void resendUsesStoredEmailEvenWhenRequestEmailDiffers() {
        String stored = "Stored@Test.local";
        accountCache = singleAccountCache("case2", stored);
        throttle = newService();

        enterChallenge("case2");
        assertEquals(1, mailCount.get());
        now.addAndGet(seconds(61));

        assertTrue(throttle.issueChallenge("case2", "STORED@test.local", IP));
        assertEquals(stored, sentEmails.get(1), "重发收件人必须是账号存储邮箱");

        // 新码仍以存储邮箱为 key，可用请求的大小写变体完成校验
        throttle.recordChallengeVerified("case2", "stored@test.local", codeOfEmail(stored));
    }

    @Test
    void challengeEmailFallsBackToRequestEmailWhenStoredMissing() {
        accountCache = Caffeine.newBuilder().maximumSize(16).build(account -> {
            AccountPO po = new AccountPO();
            po.setAccount(account);
            po.setEmail(null); // 账号没有存储邮箱的异常数据
            return po;
        });
        throttle = newService();

        fail("case3");
        fail("case3");
        ApiException challenge = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.recordPasswordFailure("case3", LoginDevice.WEB_PC, IP, AccountType.EMAIL));
        assertEquals(Boolean.FALSE, dataOf(challenge).get("codeSent"), "存储邮箱缺失时自动发信失败");
        assertEquals(0, sentEmails.size());

        // 显式重发回退到请求邮箱
        assertTrue(throttle.issueChallenge("case3", "Fallback@Test.local", IP));
        assertEquals("Fallback@Test.local", sentEmails.get(0), "存储邮箱缺失时才允许用请求邮箱兜底");
    }

    // ────────────── 红队 A#6：验证码两阶段消费（锁定不消费 / DB 写失败不消费） ──────────────

    @Test
    void lockedAccountChallengeVerifyThrows429002AndKeepsCode() {
        enterChallenge("lk1");
        String code = codeOf("lk1");
        // 模拟并发/前序请求已锁定：锁定 SQL 会清 challenge_required
        exec("UPDATE login_throttle SET locked_until = " + (now.get() + minutes(10))
                + ", challenge_required = FALSE WHERE account = 'lk1'");
        int mailsBefore = mailCount.get();

        ApiException locked = assertApiError(ErrorCode.LOGIN_LOCKED,
                () -> throttle.recordChallengeVerified("lk1", "lk1@example.com", code));
        assertEquals(600L, longOf(dataOf(locked).get("retryAfterSeconds")));
        assertEquals(mailsBefore, mailCount.get(), "锁定态不得发信");
        assertNotNull(verifyCodeCache.getIfPresent(new VerifyCodeKey("lk1@example.com", VerifyCodeType.LOGIN)),
                "锁定态不得消费验证码");

        // 解锁后同一码仍可用；第二次再用同一码 → 已消费 404003
        exec("UPDATE login_throttle SET locked_until = NULL, challenge_required = TRUE WHERE account = 'lk1'");
        throttle.recordChallengeVerified("lk1", "lk1@example.com", code);
        assertApiError(ErrorCode.VERIFY_CODE_INVALID,
                () -> throttle.recordChallengeVerified("lk1", "lk1@example.com", code));
    }

    @Test
    void challengeVerifyDoesNotConsumeCodeWhenDbGraceUpdateFails() {
        enterChallenge("cf1");
        String code = codeOf("cf1");

        LoginThrottleService failing = newServiceFailingMarkVerified();
        assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> failing.recordChallengeVerified("cf1", "cf1@example.com", code));
        assertNotNull(verifyCodeCache.getIfPresent(new VerifyCodeKey("cf1@example.com", VerifyCodeType.LOGIN)),
                "DB 宽限没有写入成功时不得消费验证码");

        // 正常服务仍能用同一码完成校验（证明码未被消费掉）
        throttle.recordChallengeVerified("cf1", "cf1@example.com", code);
    }

    @Test
    void publicIpCooldownCheckThrowsAndIsNoOpWhenDisabled() {
        ipThrottleCache.put("9.9.9.9", new IpThrottleState(now.get(), 10, now.get() + minutes(5)));
        ApiException e = assertApiError(ErrorCode.LOGIN_IP_THROTTLED,
                () -> throttle.assertIpNotCooling("9.9.9.9"));
        assertEquals(300L, longOf(dataOf(e).get("retryAfterSeconds")));
        // 空 IP / 关闭开关 → no-op
        throttle.assertIpNotCooling(null);
        throttle.assertIpNotCooling("  ");
        props.enabled = false;
        throttle = newService();
        throttle.assertIpNotCooling("9.9.9.9");
    }

    // ────────────── D-1：VerifyCode type=Login 未注册/已注册统一 401012（消除枚举 oracle） ──────────────

    @Test
    void unknownEmailChallengeResponseIsFieldIdenticalToRegisteredNonChallenge() {
        // 未注册分支：控制器在 accountIndex 查不到账号时直接抛 challengeRequiredForUnknown
        ApiException unknown = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> {
                    throw throttle.challengeRequiredForUnknown("ghost@test.local");
                });
        Map<String, Object> unknownData = dataOf(unknown);

        // 已注册非挑战态：开关关闭时 issueChallenge 直接 401012（LoginThrottleService disabled 分支）
        props.enabled = false;
        throttle = newService();
        ApiException registered = assertApiError(ErrorCode.LOGIN_CHALLENGE_REQUIRED,
                () -> throttle.issueChallenge("reg1", "reg1@example.com", IP));
        Map<String, Object> registeredData = dataOf(registered);

        assertEquals(unknown.errorCode(), registered.errorCode(), "错误码必须一致");
        assertEquals(unknown.description(), registered.description(), "description 必须一致");
        assertEquals(registeredData.keySet(), unknownData.keySet(), "data 字段集合必须逐字段一致");
        assertEquals(Boolean.FALSE, unknownData.get("codeSent"), "未注册必须 codeSent=false");
        assertEquals(Boolean.FALSE, registeredData.get("codeSent"));
        assertEquals(0L, longOf(unknownData.get("retryAfterSeconds")), "未注册必须 retryAfterSeconds=0");
        assertEquals(0L, longOf(registeredData.get("retryAfterSeconds")));
        assertEquals("g***@test.local", unknownData.get("email"), "未注册邮箱脱敏：首字符***@域");
        assertEquals("r***@example.com", registeredData.get("email"), "已注册邮箱脱敏：首字符***@域");
        assertEquals(0, mailCount.get(), "未注册/已注册统一 401012 均不得发信");
        assertEquals(0, rowCount(), "未注册不得创建 login_throttle 行");
    }

    // ────────────────────────────── 测试夹具 ──────────────────────────────

    /**
     * 绕过静态注入配置的测试属性（生产里由 Solon 注入静态字段，getter 固定返回默认值）
     */
    private static final class TestProperties extends LoginThrottleProperties {
        boolean enabled = true;
        int windowMinutes = 30;
        int maxFailures = 3;
        int lockMinutes = 10;
        int verifyGraceMinutes = 10;
        int codeResendSeconds = 60;
        int dailyLimitPerAccount = 10;
        int dailyLimitPerIp = 30;
        int ipFailureThreshold = 10;
        int ipWindowMinutes = 10;
        int ipCooldownMinutes = 5;

        @Override
        public boolean enabled() {
            return enabled;
        }

        @Override
        public int windowMinutes() {
            return windowMinutes;
        }

        @Override
        public int maxFailures() {
            return maxFailures;
        }

        @Override
        public int lockMinutes() {
            return lockMinutes;
        }

        @Override
        public int verifyGraceMinutes() {
            return verifyGraceMinutes;
        }

        @Override
        public int codeResendSeconds() {
            return codeResendSeconds;
        }

        @Override
        public int dailyLimitPerAccount() {
            return dailyLimitPerAccount;
        }

        @Override
        public int dailyLimitPerIp() {
            return dailyLimitPerIp;
        }

        @Override
        public int ipFailureThreshold() {
            return ipFailureThreshold;
        }

        @Override
        public int ipWindowMinutes() {
            return ipWindowMinutes;
        }

        @Override
        public int ipCooldownMinutes() {
            return ipCooldownMinutes;
        }
    }

    /**
     * 真实 H2（MySQL 模式）库：建表 + MyBatis-Plus 配置，每个用例独立库名，互不干扰
     */
    private static final class TestDb implements AutoCloseable {
        private static final String DDL = """
                CREATE TABLE login_throttle (
                    account VARCHAR(8) NOT NULL PRIMARY KEY,
                    window_start BIGINT NOT NULL,
                    fail_count INT NOT NULL DEFAULT 0,
                    challenge_required BOOLEAN NOT NULL DEFAULT FALSE,
                    challenge_sent_at BIGINT,
                    send_count INT NOT NULL DEFAULT 0,
                    send_window_start BIGINT,
                    verified_until BIGINT,
                    with_code_fail_count INT NOT NULL DEFAULT 0,
                    locked_until BIGINT,
                    last_fail_ip VARCHAR(45),
                    updated_at BIGINT NOT NULL
                )
                """;

        private final SqlSessionFactory factory;
        private final List<SqlSession> sessions = Collections.synchronizedList(new ArrayList<>());

        TestDb(String name) {
            String url = "jdbc:h2:mem:" + name + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000";
            MybatisConfiguration configuration = new MybatisConfiguration();
            GlobalConfigUtils.setGlobalConfig(configuration,
                    new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig()));
            configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(),
                    new UnpooledDataSource("org.h2.Driver", url, "sa", "")));
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "test"), LoginThrottlePO.class);
            configuration.addMapper(LoginThrottleMapper.class);
            this.factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
            try (SqlSession session = factory.openSession(true)) {
                session.getConnection().createStatement().execute(DDL);
            } catch (SQLException e) {
                throw new IllegalStateException("建表失败", e);
            }
        }

        LoginThrottleMapper mapper() {
            SqlSession session = factory.openSession(true);
            sessions.add(session);
            return session.getMapper(LoginThrottleMapper.class);
        }

        @Override
        public void close() {
            synchronized (sessions) {
                for (SqlSession session : sessions) {
                    try {
                        session.close();
                    } catch (RuntimeException ignored) {
                        // 关闭失败不影响用例结论
                    }
                }
                sessions.clear();
            }
        }
    }
}
