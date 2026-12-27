package xyz.apleax.ALogin.Service.TwoFactor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.SQL.Service.IAccountTwoFactorService;
import xyz.apleax.ALogin.SQL.Service.ITwoFactorEnrollmentService;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TOTP 密钥静态加密：随机 nonce、上下文绑定、篡改失败关闭、缺钥不补新钥。
 */
class TwoFactorKeyServiceTest {
    private static final String SECRET = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP";

    @TempDir
    Path tempDir;

    @Test
    void encryptsWithRandomNonceAndDecryptsOnlyInSameContext() {
        TwoFactorKeyService keys = TwoFactorKeyService.forTest(tempDir.resolve("two-factor-keys.json"));
        TwoFactorKeyService.EncryptedSecret first = keys.encrypt("acct0001", "cred-1", "ACTIVE", SECRET);
        TwoFactorKeyService.EncryptedSecret second = keys.encrypt("acct0001", "cred-1", "ACTIVE", SECRET);
        assertFalse(Arrays.equals(first.ciphertext(), second.ciphertext()), "相同明文两次加密必须因随机 nonce 不同");
        assertFalse(new String(first.ciphertext(), StandardCharsets.ISO_8859_1).contains(SECRET), "密文不得含明文");
        assertEquals(1, first.keyVersion());
        assertEquals(SECRET, keys.decrypt("acct0001", "cred-1", "ACTIVE", first.ciphertext(), first.keyVersion()));
        assertUnavailable(() -> keys.decrypt("acct0002", "cred-1", "ACTIVE", first.ciphertext(), first.keyVersion()));
        assertUnavailable(() -> keys.decrypt("acct0001", "cred-2", "ACTIVE", first.ciphertext(), first.keyVersion()));
        assertUnavailable(() -> keys.decrypt("acct0001", "cred-1", "PENDING", first.ciphertext(), first.keyVersion()));
        assertUnavailable(() -> keys.decrypt("acct0001", "cred-1", "ACTIVE", first.ciphertext(), 2));
    }

    @Test
    void tamperedCiphertextOrTagFailsClosed() {
        TwoFactorKeyService keys = TwoFactorKeyService.forTest(tempDir.resolve("two-factor-keys.json"));
        TwoFactorKeyService.EncryptedSecret sealed = keys.encrypt("acct0001", "cred-1", "ACTIVE", SECRET);
        for (int index : new int[]{0, 1, sealed.ciphertext().length / 2, sealed.ciphertext().length - 1}) {
            byte[] altered = sealed.ciphertext().clone();
            altered[index] ^= 0x01;
            assertUnavailable(() -> keys.decrypt("acct0001", "cred-1", "ACTIVE", altered, sealed.keyVersion()));
        }
        assertUnavailable(() -> keys.decrypt("acct0001", "cred-1", "ACTIVE", new byte[10], sealed.keyVersion()));
    }

    @Test
    void corruptFileMakesServiceUnavailableWithoutReturningPlaintext() throws Exception {
        Path file = tempDir.resolve("two-factor-keys.json");
        Files.writeString(file, "{not-json");
        TwoFactorKeyService keys = TwoFactorKeyService.forTest(file);
        keys.start(); // 不拖垮整个服务启动
        assertUnavailable(() -> keys.encrypt("acct0001", "cred-1", "ACTIVE", SECRET));
        assertEquals("{not-json", Files.readString(file), "损坏文件不得被自动覆盖");
    }

    @Test
    void missingKeyWithExistingCredentialRowsDoesNotGenerateReplacement() {
        Path file = tempDir.resolve("two-factor-keys.json");
        TwoFactorKeyService keys = new TwoFactorKeyService(file,
                countingService(IAccountTwoFactorService.class, 1),
                countingService(ITwoFactorEnrollmentService.class, 0));
        keys.start();
        assertUnavailable(() -> keys.encrypt("acct0001", "cred-1", "ACTIVE", SECRET));
        assertFalse(Files.exists(file), "已有 2FA 凭据时丢失主密钥不得悄悄生成新钥");
        assertTrue(tempDir.toFile().isDirectory());
    }

    @Test
    void missingKeyOnEmptyDatabaseIsCreatedOnceAndReused() throws Exception {
        Path file = tempDir.resolve("two-factor-keys.json");
        TwoFactorKeyService first = new TwoFactorKeyService(file,
                countingService(IAccountTwoFactorService.class, 0),
                countingService(ITwoFactorEnrollmentService.class, 0));
        TwoFactorKeyService.EncryptedSecret sealed = first.encrypt("acct0001", "cred-1", "ACTIVE", SECRET);
        assertTrue(Files.exists(file));
        byte[] before = Files.readAllBytes(file);
        TwoFactorKeyService second = new TwoFactorKeyService(file,
                countingService(IAccountTwoFactorService.class, 1),
                countingService(ITwoFactorEnrollmentService.class, 0));
        assertEquals(SECRET, second.decrypt("acct0001", "cred-1", "ACTIVE", sealed.ciphertext(), sealed.keyVersion()));
        assertArrayEquals(before, Files.readAllBytes(file), "已有密钥文件只读复用，不改写");
    }

    private static void assertUnavailable(Executable action) {
        ApiException e = assertThrows(ApiException.class, action::run);
        assertEquals(ErrorCode.TWO_FACTOR_UNAVAILABLE, e.errorCode());
    }

    @FunctionalInterface
    private interface Executable {
        void run() throws Exception;
    }

    @SuppressWarnings("unchecked")
    private static <T> T countingService(Class<T> type, long count) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "count" -> count;
                case "toString" -> "Counting" + type.getSimpleName();
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> throw new UnsupportedOperationException(method.getName());
            };
        });
    }
}
