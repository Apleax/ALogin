package xyz.apleax.ALogin.Service.Account;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.Util.Encrypt.EncryptorSelector;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B3-2：未知账号 dummy Argon2 的编排单测（用假加密器，不跑真实哈希）。
 * <p>
 * 覆盖：必须走 {@link Argon2Gate}（闸门在飞数归零、排队超时按 429004 上抛）、固定 dummy 输入、
 * pepper 启用时带 current secret、Argon2 未注册时静默跳过、常量时间比较结果被忽略。
 *
 * @author Apleax
 */
class LoginServiceImplDummyTest {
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

    private FakeArgon2 argon2;
    private EncryptorSelector selector;
    private Argon2Gate gate;
    private PepperService pepper;

    @BeforeEach
    void setUp() {
        argon2 = new FakeArgon2();
        selector = new EncryptorSelector(List.of(argon2));
        gate = new Argon2Gate(2, 5000);
        pepper = new PepperService(false, tempDir.resolve("peppers.json"), ZERO_COUNTER);
        pepper.start();
    }

    @Test
    void dummyCheckRunsThroughGateAndIgnoresCompareResult() {
        assertEquals(0, argon2.calls.get());
        LoginServiceImpl.dummyPasswordCheck(gate, pepper, selector);

        assertEquals(1, argon2.calls.get(), "必须执行一次哈希");
        assertEquals("b3-2-dummy-password", argon2.lastPassword, "固定 dummy 密码");
        assertEquals("0123456789abcdef0123456789abcdef", argon2.lastSalt, "固定 dummy salt");
        assertNull(argon2.lastSecret, "pepper 关闭时不带 secret");
        assertEquals(0, gate.inFlight(), "闸门许可必须已释放");
        assertTrue(gate.highWaterMark() >= 1, "必须经过 Argon2Gate");
    }

    @Test
    void dummyCheckUsesCurrentPepperSecretWhenEnabled() {
        pepper = new PepperService(true, tempDir.resolve("peppers-pepper.json"), ZERO_COUNTER);
        pepper.start();
        assertNotNull(pepper.secret(1), "新 pepper 文件应自动创建 current=1");

        LoginServiceImpl.dummyPasswordCheck(gate, pepper, selector);

        assertEquals(1, argon2.calls.get());
        assertNotNull(argon2.lastSecret, "pepper 启用时 dummy 哈希必须带 current secret");
        assertEquals(32, argon2.lastSecret.length);
        assertEquals(0, gate.inFlight());
    }

    @Test
    void dummyCheckSkipsSilentlyWhenArgon2NotRegistered() {
        EncryptorSelector noArgon2 = new EncryptorSelector(List.of(new SHA256Stub()));
        LoginServiceImpl.dummyPasswordCheck(gate, pepper, noArgon2);
        assertEquals(0, argon2.calls.get(), "未注册 Argon2 时不得调用假加密器");
        assertEquals(0, gate.inFlight());
    }

    @Test
    void dummyCheckPropagatesGateTimeoutAsLoginBusy() throws Exception {
        Argon2Gate single = new Argon2Gate(1, 50);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> single.call(() -> {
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
        try {
            ApiException e = assertThrows(ApiException.class,
                    () -> LoginServiceImpl.dummyPasswordCheck(single, pepper, selector));
            assertEquals(ErrorCode.LOGIN_BUSY, e.errorCode(), "闸门排队超时必须按 429004 上抛");
            assertEquals(0, argon2.calls.get(), "拿不到许可时不得执行哈希");
        } finally {
            release.countDown();
            holder.join(5000);
        }
    }

    /**
     * 假 Argon2：记录调用参数并立即返回固定哈希（不消耗 64MB/时间）
     */
    private static final class FakeArgon2 implements PasswordEncryptor {
        private final AtomicInteger calls = new AtomicInteger();
        private volatile String lastPassword;
        private volatile String lastSalt;
        private volatile byte[] lastSecret;

        @Override
        public String algorithmName() {
            return "ARGON2";
        }

        @Override
        public String encrypt(String password, String salt) {
            calls.incrementAndGet();
            lastPassword = password;
            lastSalt = salt;
            lastSecret = null;
            return "feedfacefeedfacefeedfacefeedface";
        }

        @Override
        public String encrypt(String password, String salt, byte[] secret) {
            calls.incrementAndGet();
            lastPassword = password;
            lastSalt = salt;
            lastSecret = secret;
            return "feedfacefeedfacefeedfacefeedface";
        }
    }

    private static final class SHA256Stub implements PasswordEncryptor {
        @Override
        public String algorithmName() {
            return "SHA256";
        }

        @Override
        public String encrypt(String password, String salt) {
            return "stub";
        }
    }
}
