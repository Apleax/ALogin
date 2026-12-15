package xyz.apleax.ALogin.Service.Account;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xyz.apleax.ALogin.BO.AccountBO;
import xyz.apleax.ALogin.Config.LoginThrottleProperties;
import xyz.apleax.ALogin.Config.VerifyCodeRateLimitProperties;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;
import xyz.apleax.ALogin.SQL.Mapper.LibreLoginMapper;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.SQL.Service.ILoginThrottleService;
import xyz.apleax.ALogin.Util.Encrypt.Argon2Encryptor;
import xyz.apleax.ALogin.Util.Encrypt.EncryptorSelector;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;
import xyz.apleax.ALogin.Util.Encrypt.SHA256Encryptor;
import xyz.apleax.ALogin.Util.VerifyCodeUtil;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.security.Security;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 红队修复的注册/重置编排验证（真实 H2 + MyBatis-Plus SQL；不启动 Solon，事务注解不生效，只验证编排顺序）：
 * <ul>
 *     <li>A#6 验证码两阶段：Argon2 闸门 429004 / 重复使用时验证码不被消费，可再次使用；</li>
 *     <li>A#7 pepper 启用时注册/重置强制使用 Argon2（即使配置的默认算法是 SHA256），关闭时保持 SHA256；</li>
 *     <li>A#9 注册的 Argon2（含闸门等待）发生在首次数据库访问之前。</li>
 * </ul>
 *
 * @author Apleax
 */
class AccountWriteFlowTest {
    private static final String IP = "127.0.0.1";
    private static final PepperService.AccountCounter ZERO_COUNTER = new PepperService.AccountCounter() {
        @Override
        public long countAll() {
            return 0;
        }

        @Override
        public long countByVersion(int version) {
            return 0;
        }
    };

    @TempDir
    Path tempDir;

    /**
     * SHA256Encryptor 依赖 "BC" provider（生产由 App.main 注册），单测里自行注册
     */
    @BeforeAll
    static void registerBouncyCastle() {
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    private final AtomicInteger dbAccesses = new AtomicInteger();
    private TestAccountDb db;
    private IAccountService accountService;
    private LibreLoginMapper libreLoginMapper;
    private LoadingCache<String, AccountPO> accountCache;
    private LoadingCache<AccountIndexCache, String> accountIndexCache;
    private LoadingCache<VerifyCodeKey, VerifyCodePOJO> verifyCodeCache;
    private Argon2Gate gate;
    private EncryptorSelector selector;
    private Path pepperFile;
    private PepperService currentPepper;
    private LoginThrottleService disabledThrottle;

    @BeforeEach
    void setUp() {
        db = new TestAccountDb();
        accountService = db.accountService(dbAccesses);
        libreLoginMapper = libreLoginMapperWithoutTable();

        accountCache = Caffeine.newBuilder().maximumSize(32).build(db::selectByAccount);
        accountIndexCache = Caffeine.newBuilder().maximumSize(32).build(this::loadAccountIndex);
        verifyCodeCache = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(30)).build(key -> null);

        gate = new Argon2Gate(2, 5000);
        selector = new EncryptorSelector(List.of(new Argon2Encryptor(), new SHA256Encryptor()));
        pepperFile = tempDir.resolve("peppers.json");
        disabledThrottle = disabledThrottle();
        // 默认关闭 pepper；需要启用的用例显式调用 enabledPepper()（会重建 currentPepper）
        currentPepper = new PepperService(false, pepperFile, ZERO_COUNTER);
        currentPepper.start();
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    // ===== A#6 / A#9：注册验证码两阶段 + 哈希先于数据库 =====

    @Test
    void registerCodeSurvivesArgon2GateTimeout() throws Exception {
        gate = new Argon2Gate(1, 50);
        RegisterServiceImpl service = registerService(new Argon2Encryptor());
        VerifyCodeKey key = registerKey("reg1@test.local");
        putCode(key, "Ab3x");

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> gate.call(() -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        holder.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));

        ApiException error = assertThrows(ApiException.class,
                () -> service.register(accountBO("reg1@test.local"), "Ab3x", IP));
        assertEquals(ErrorCode.LOGIN_BUSY, error.errorCode());
        assertNotNull(verifyCodeCache.getIfPresent(key), "429004 后注册验证码必须仍然有效（不能被消费）");
        assertEquals(0, db.accountCount(), "429004 时不得落库");

        release.countDown();
        holder.join(5000);

        String account = service.register(accountBO("reg1@test.local"), "Ab3x", IP);
        assertNotNull(account);
        assertNull(verifyCodeCache.getIfPresent(key), "成功注册后验证码必须被消费");
        assertEquals(1, db.accountCount());
    }

    @Test
    void registerHashesBeforeFirstDatabaseAccess() {
        RecordingArgon2 recorder = new RecordingArgon2(dbAccesses);
        RegisterServiceImpl service = registerService(recorder);
        VerifyCodeKey key = registerKey("order1@test.local");
        putCode(key, "Ab3x");

        String account = service.register(accountBO("order1@test.local"), "Ab3x", IP);

        assertEquals(0, recorder.dbAccessesAtHash.get(),
                "Argon2 执行时不得已经访问过数据库（A#9：事务连接不得跨闸门等待被持有）");
        assertTrue(dbAccesses.get() > 0, "哈希之后必须发生数据库访问（查重/生成账号/保存）");
        AccountPO row = db.selectByAccount(account);
        assertNotNull(row);
        assertEquals("ARGON2", row.getAlgorithm());
        assertEquals(recorder.encrypt("Passw0rd!123", row.getSalt()), row.getPassword());
    }

    // ===== A#7：pepper 启用时强制 Argon2 =====

    @Test
    void registerWithPepperEnabledForcesArgon2EvenIfConfiguredAlgorithmIsSha256() {
        PepperService pepper = enabledPepper();
        RegisterServiceImpl service = registerService(new SHA256Encryptor());
        putCode(registerKey("argon1@test.local"), "Ab3x");

        String account = service.register(accountBO("argon1@test.local"), "Ab3x", IP);

        AccountPO row = db.selectByAccount(account);
        assertEquals("ARGON2", row.getAlgorithm(), "pepper 启用时注册必须写 ARGON2，不能沿用 SHA256 配置");
        assertEquals(1, row.getPepperVersion());
        byte[] secret = pepper.secret(1);
        assertNotNull(secret);
        assertEquals(new Argon2Encryptor().encrypt("Passw0rd!123", row.getSalt(), secret), row.getPassword(),
                "新哈希必须能用 current pepper secret 验证");
    }

    @Test
    void registerWithPepperDisabledKeepsConfiguredSha256() {
        disabledPepper();
        RegisterServiceImpl service = registerService(new SHA256Encryptor());
        putCode(registerKey("sha1@test.local"), "Ab3x");

        String account = service.register(accountBO("sha1@test.local"), "Ab3x", IP);

        AccountPO row = db.selectByAccount(account);
        assertEquals("SHA256", row.getAlgorithm(), "pepper 关闭时保持配置的默认算法");
        assertNull(row.getPepperVersion());
        assertEquals(new SHA256Encryptor().encrypt("Passw0rd!123", row.getSalt()), row.getPassword());
    }

    @Test
    void resetPasswordWithPepperEnabledForcesArgon2() {
        PepperService pepper = enabledPepper();
        insertAccount("10000001", "reset1@test.local", new SHA256Encryptor().encrypt("OldPass!123", "oldSalt"),
                "oldSalt", "SHA256");
        ResetPasswordServiceImpl service = resetService(new SHA256Encryptor());
        VerifyCodeKey key = resetKey("reset1@test.local");
        putCode(key, "Cd4y");

        service.resetPassword("reset1@test.local", "Cd4y", "NewPass!777");

        AccountPO row = db.selectByEmail("reset1@test.local");
        assertEquals("ARGON2", row.getAlgorithm(), "pepper 启用时重置必须写 ARGON2");
        assertEquals(1, row.getPepperVersion());
        assertEquals(new Argon2Encryptor().encrypt("NewPass!777", row.getSalt(), pepper.secret(1)), row.getPassword());
        assertNull(verifyCodeCache.getIfPresent(key), "重置成功后验证码必须被消费");
    }

    // ===== A#6：重置验证码两阶段 =====

    @Test
    void resetCodeSurvivesArgon2GateTimeout() throws Exception {
        disabledPepper();
        insertAccount("10000002", "reset2@test.local", new SHA256Encryptor().encrypt("OldPass!123", "oldSalt"),
                "oldSalt", "SHA256");
        gate = new Argon2Gate(1, 50);
        ResetPasswordServiceImpl service = resetService(new Argon2Encryptor());
        VerifyCodeKey key = resetKey("reset2@test.local");
        putCode(key, "Cd4y");

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> gate.call(() -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        holder.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));

        ApiException error = assertThrows(ApiException.class,
                () -> service.resetPassword("reset2@test.local", "Cd4y", "NewPass!777"));
        assertEquals(ErrorCode.LOGIN_BUSY, error.errorCode());
        assertNotNull(verifyCodeCache.getIfPresent(key), "429004 后重置验证码必须仍然有效");
        assertEquals("SHA256", db.selectByEmail("reset2@test.local").getAlgorithm(), "429004 时不得改密码");

        release.countDown();
        holder.join(5000);

        service.resetPassword("reset2@test.local", "Cd4y", "NewPass!777");
        assertNull(verifyCodeCache.getIfPresent(key), "成功重置后验证码必须被消费");
        AccountPO row = db.selectByEmail("reset2@test.local");
        assertEquals("ARGON2", row.getAlgorithm());
    }

    @Test
    void resetDoesNotUpdatePasswordWhenCodeAlreadyConsumed() {
        disabledPepper();
        insertAccount("10000003", "reset3@test.local", "oldHash", "oldSalt", "SHA256");
        ResetPasswordServiceImpl service = resetService(new Argon2Encryptor());
        VerifyCodeKey key = resetKey("reset3@test.local");
        putCode(key, "Cd4y");
        // 并发请求已把码消费
        assertTrue(VerifyCodeUtil.consumeVerifyCode(verifyCodeCache, key, "Cd4y"));

        ApiException error = assertThrows(ApiException.class,
                () -> service.resetPassword("reset3@test.local", "Cd4y", "NewPass!777"));
        assertEquals(ErrorCode.VERIFY_CODE_INVALID, error.errorCode());
        assertEquals("oldHash", db.selectByEmail("reset3@test.local").getPassword(), "码已消费时不得改密码");
    }

    // ===== B3-1 / R-03：重置密码不再枚举注册邮箱 =====

    @Test
    void resetUnknownEmailWithWrongCodeReturnsVerifyCodeInvalid() {
        disabledPepper();
        ResetPasswordServiceImpl service = resetService(new Argon2Encryptor());

        ApiException error = assertThrows(ApiException.class,
                () -> service.resetPassword("ghost1@test.local", "Ab3x", "NewPass!777"));

        assertEquals(ErrorCode.VERIFY_CODE_INVALID, error.errorCode(), "未知邮箱必须与验证码错误一致（404003）");
        assertNotEquals(ErrorCode.EMAIL_NOT_REGISTERED, error.errorCode(), "不得再返回 404001 该邮箱未注册");
    }

    @Test
    void resetUnknownEmailWithValidCachedCodeStillReturnsVerifyCodeInvalid() {
        disabledPepper();
        ResetPasswordServiceImpl service = resetService(new Argon2Encryptor());
        String email = "ghost2@test.local";
        // 模拟"验证码有效但账号不存在"（例如账号在验证码校验期间被并发删除）：走到 update 0 行分支
        putCode(resetKey(email), "Cd4y");

        ApiException error = assertThrows(ApiException.class,
                () -> service.resetPassword(email, "Cd4y", "NewPass!777"));

        assertEquals(ErrorCode.VERIFY_CODE_INVALID, error.errorCode(), "update 0 行也必须按 404003 统一返回");
        assertNotEquals(ErrorCode.EMAIL_NOT_REGISTERED, error.errorCode(), "不得再返回 404001 该邮箱未注册");
        assertNull(verifyCodeCache.getIfPresent(resetKey(email)), "验证码按两阶段语义已被消费");
    }

    @Test
    void resetRegisteredAndUnknownEmailsWithWrongCodeReturnSameError() {
        disabledPepper();
        insertAccount("10000004", "reset4@test.local", "oldHash", "oldSalt", "SHA256");
        ResetPasswordServiceImpl service = resetService(new Argon2Encryptor());

        ApiException registered = assertThrows(ApiException.class,
                () -> service.resetPassword("reset4@test.local", "Wrong", "NewPass!777"));
        ApiException unknown = assertThrows(ApiException.class,
                () -> service.resetPassword("ghost3@test.local", "Wrong", "NewPass!777"));

        assertEquals(ErrorCode.VERIFY_CODE_INVALID, registered.errorCode());
        assertEquals(registered.errorCode(), unknown.errorCode(), "已注册错码与未知邮箱必须同错误码");
        assertEquals(registered.description(), unknown.description(), "两者文案必须一致");
        assertEquals("oldHash", db.selectByEmail("reset4@test.local").getPassword(), "错码不得改密码");
    }

    // ===== 夹具 =====

    private RegisterServiceImpl registerService(PasswordEncryptor configured) {
        return new RegisterServiceImpl(accountService, accountCache, accountIndexCache, verifyCodeCache,
                configured, selector, libreLoginMapper, currentPepper, gate);
    }

    private ResetPasswordServiceImpl resetService(PasswordEncryptor configured) {
        return new ResetPasswordServiceImpl(accountService, accountCache, accountIndexCache, verifyCodeCache,
                configured, selector, currentPepper, gate, disabledThrottle);
    }

    private PepperService enabledPepper() {
        currentPepper = new PepperService(true, pepperFile, ZERO_COUNTER);
        currentPepper.start();
        return currentPepper;
    }

    private PepperService disabledPepper() {
        currentPepper = new PepperService(false, pepperFile, ZERO_COUNTER);
        currentPepper.start();
        return currentPepper;
    }

    private String loadAccountIndex(AccountIndexCache index) {
        var query = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AccountPO>()
                .select(AccountPO::getAccount);
        if (index.index() == AccountType.EMAIL) query.eq(AccountPO::getEmail, index.value());
        else query.eq(AccountPO::getAccount, index.value());
        AccountPO po = accountService.getOne(query);
        return po == null ? null : po.getAccount();
    }

    private void putCode(VerifyCodeKey key, String code) {
        verifyCodeCache.put(key, new VerifyCodePOJO(code, System.currentTimeMillis() / 1000));
    }

    private static VerifyCodeKey registerKey(String email) {
        return new VerifyCodeKey(email, VerifyCodeType.REGISTER);
    }

    private static VerifyCodeKey resetKey(String email) {
        return new VerifyCodeKey(email, VerifyCodeType.RESET_PASSWORD);
    }

    private static AccountBO accountBO(String email) {
        AccountBO bo = new AccountBO();
        bo.setEmail(email);
        bo.setPassword("Passw0rd!123");
        return bo;
    }

    private void insertAccount(String account, String email, String password, String salt, String algorithm) {
        AccountPO po = new AccountPO();
        po.setAccount(account);
        po.setEmail(email);
        po.setNickName("n" + account);
        po.setPassword(password);
        po.setSalt(salt);
        po.setAlgorithm(algorithm);
        po.setRegistrationTime(System.currentTimeMillis() / 1000);
        po.setMcUuid(UUID.randomUUID());
        assertEquals(1, db.mapper().insert(po));
    }

    /**
     * LibreLogin 表在单测库中不存在：selectList 返回空列表（生产里"表不存在"也是被 catch 的路径）
     */
    private LibreLoginMapper libreLoginMapperWithoutTable() {
        return (LibreLoginMapper) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{LibreLoginMapper.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "selectList" -> List.of();
                    case "toString" -> "TestLibreLoginMapper";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException("测试夹具未实现: " + method.getName());
                });
    }

    /**
     * 关闭状态的限流服务（clear 为 no-op，不触库），用于重置成功路径
     */
    private LoginThrottleService disabledThrottle() {
        LoginThrottleProperties properties = new LoginThrottleProperties() {
            @Override
            public boolean enabled() {
                return false;
            }
        };
        ILoginThrottleService throttleService = (ILoginThrottleService) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{ILoginThrottleService.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException("限流关闭时不应访问: " + method.getName());
                });
        Cache<String, IpThrottleState> ipThrottleCache = Caffeine.newBuilder().build();
        Cache<String, IpSendQuota> ipSendQuotaCache = Caffeine.newBuilder().build();
        return new LoginThrottleService(throttleService, properties, accountCache,
                ipThrottleCache, ipSendQuotaCache, verifyCodeCache,
                new VerifyCodeQuotaService(new VerifyCodeRateLimitProperties()));
    }

    /**
     * 记录"执行哈希那一刻已经发生过多少次数据库访问"，用于 A#9 的顺序断言
     */
    private static final class RecordingArgon2 implements PasswordEncryptor {
        private final Argon2Encryptor delegate = new Argon2Encryptor();
        private final AtomicInteger dbAccesses;
        private final AtomicInteger dbAccessesAtHash = new AtomicInteger(-1);

        private RecordingArgon2(AtomicInteger dbAccesses) {
            this.dbAccesses = dbAccesses;
        }

        @Override
        public String algorithmName() {
            return "ARGON2";
        }

        @Override
        public String encrypt(String password, String salt) {
            dbAccessesAtHash.set(dbAccesses.get());
            return delegate.encrypt(password, salt);
        }

        @Override
        public String encrypt(String password, String salt, byte[] secret) {
            dbAccessesAtHash.set(dbAccesses.get());
            return delegate.encrypt(password, salt, secret);
        }
    }
}
