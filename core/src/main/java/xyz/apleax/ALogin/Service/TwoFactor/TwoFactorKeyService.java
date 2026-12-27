package xyz.apleax.ALogin.Service.TwoFactor;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.noear.solon.Solon;
import org.noear.solon.annotation.Managed;
import org.noear.solon.core.bean.LifecycleBean;
import org.noear.solon.core.util.ResourceUtil;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.Config.TwoFactorKeyProperties;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.SQL.Service.IAccountTwoFactorService;
import xyz.apleax.ALogin.SQL.Service.ITwoFactorEnrollmentService;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 双因素主密钥文件与 TOTP 密钥加解密。
 * <p>
 * 独立于 pepper：pepper 可关闭/轮换，不能拿它当生命周期不同的 TOTP 密钥。文件只存 32 字节主密钥，
 * 数据库只存 AES-256-GCM 密文；nonce 随机，账号/用途/凭据编号作为附加认证数据。
 * 缺失或损坏时，只要库里已有 2FA 凭据就绝不自动补一把新钥，而是失败关闭并报 503030。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class TwoFactorKeyService implements LifecycleBean {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int FORMAT_VERSION = 1;
    private static final int MIN_CIPHERTEXT_BYTES = 1 + NONCE_BYTES + TAG_BITS / 8;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final TwoFactorKeyProperties properties;
    private final IAccountTwoFactorService activeService;
    private final ITwoFactorEnrollmentService pendingService;
    private final Path fileOverride;
    private final Object lock = new Object();
    private volatile KeyFile data;
    private volatile Path file;
    private volatile boolean loaded;

    public TwoFactorKeyService(TwoFactorKeyProperties properties,
                               @Ds("DataBase") IAccountTwoFactorService activeService,
                               @Ds("DataBase") ITwoFactorEnrollmentService pendingService) {
        this.properties = properties;
        this.activeService = activeService;
        this.pendingService = pendingService;
        this.fileOverride = null;
    }

    /**
     * 单元测试用：显式文件路径 + 两个用于判断“库里是否已有凭据”的计数依赖。
     */
    TwoFactorKeyService(Path file, IAccountTwoFactorService activeService,
                        ITwoFactorEnrollmentService pendingService) {
        this.properties = null;
        this.activeService = activeService;
        this.pendingService = pendingService;
        this.fileOverride = file.toAbsolutePath().normalize();
    }

    /**
     * 测试夹具入口：空库语义、只用指定路径的独立密钥文件（不参与生产注入）。
     */
    public static TwoFactorKeyService forTest(Path file) {
        return new TwoFactorKeyService(file, null, null);
    }

    @Override
    public void start() {
        try {
            ensureLoaded();
            log.info("TwoFactorKeyService Loading Complete：file={}，current={}", file, data.current());
        } catch (ApiException e) {
            // 不让整个服务起不来：未开 2FA 的账号不受影响，已开启的账号在验证时失败关闭。
            log.error("双因素密钥当前不可用，已开启双因素验证的账号将被拒绝验证；file={}", file, e.getCause());
        }
    }

    /**
     * 加密一条新生成的 TOTP Base32 密钥。
     */
    public EncryptedSecret encrypt(String account, String credentialId, String purpose, String plaintextBase32) {
        ensureLoaded();
        KeyFile snapshot = data;
        validateAadPart(account);
        validateAadPart(credentialId);
        validateAadPart(purpose);
        try {
            byte[] key = decodeKey(snapshot.keys().get(snapshot.current()));
            byte[] nonce = new byte[NONCE_BYTES];
            RANDOM.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad(account, credentialId, purpose));
            byte[] sealed = cipher.doFinal(plaintextBase32.getBytes(StandardCharsets.UTF_8));
            ByteBuffer out = ByteBuffer.allocate(1 + NONCE_BYTES + sealed.length);
            out.put((byte) FORMAT_VERSION).put(nonce).put(sealed);
            return new EncryptedSecret(out.array(), snapshot.current());
        } catch (GeneralSecurityException e) {
            log.error("双因素密钥加密失败，account={}，purpose={}", account, purpose);
            throw ApiException.causedBy(ErrorCode.TWO_FACTOR_UNAVAILABLE, e);
        }
    }

    /**
     * 解密；任何格式/版本/AAD/认证标签错误都失败关闭，不返回部分明文。
     */
    public String decrypt(String account, String credentialId, String purpose,
                          byte[] sealed, Integer keyVersion) {
        if (sealed == null || sealed.length < MIN_CIPHERTEXT_BYTES || keyVersion == null) {
            throw unavailable(null);
        }
        ensureLoaded();
        KeyFile snapshot = data;
        try {
            byte[] key = decodeKey(snapshot.keys().get(keyVersion));
            ByteBuffer in = ByteBuffer.wrap(sealed);
            if (in.get() != (byte) FORMAT_VERSION) throw unavailable(null);
            byte[] nonce = new byte[NONCE_BYTES];
            in.get(nonce);
            byte[] body = new byte[in.remaining()];
            in.get(body);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad(account, credentialId, purpose));
            return new String(cipher.doFinal(body), StandardCharsets.UTF_8);
        } catch (AEADBadTagException e) {
            log.error("双因素密钥解密认证失败，account={}，purpose={}", account, purpose);
            throw unavailable(e);
        } catch (GeneralSecurityException | RuntimeException e) {
            if (e instanceof ApiException api) throw api;
            log.error("双因素密钥解密失败，account={}，purpose={}", account, purpose);
            throw unavailable(e);
        }
    }

    /**
     * 当前主密钥版本（新密文使用）。
     */
    public int currentVersion() {
        ensureLoaded();
        return data.current();
    }

    /**
     * 仅用于管理排查/测试的路径；不读取内容。
     */
    public Path file() {
        if (file != null) return file;
        return resolvePath(properties == null ? TwoFactorKeyProperties.DEFAULT_FILE : properties.file());
    }

    private void ensureLoaded() {
        if (loaded) return;
        synchronized (lock) {
            if (loaded) return;
            file = properties == null ? fileOverride : resolvePath(properties.file());
            if (file == null) throw unavailable(null);
            try {
                withFileLock(() -> loadOrCreate());
                loaded = true;
            } catch (ApiException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                log.error("加载双因素密钥文件失败：{}", file);
                throw unavailable(e);
            }
        }
    }

    private void loadOrCreate() throws IOException {
        if (Files.exists(file)) {
            data = readAndValidate();
            return;
        }
        if (credentialRowCount() > 0) {
            throw unavailable(null);
        }
        byte[] key = new byte[KEY_BYTES];
        RANDOM.nextBytes(key);
        Map<Integer, String> keys = new LinkedHashMap<>();
        keys.put(1, Base64.getEncoder().encodeToString(key));
        KeyFile created = new KeyFile(1, Collections.unmodifiableMap(keys));
        writeAtomically(created);
        data = created;
        log.warn("双因素密钥文件 {} 不存在且库中无 2FA 凭据，已自动创建版本 1；请立即单独备份", file);
    }

    private KeyFile readAndValidate() throws IOException {
        KeyFile parsed;
        try {
            parsed = MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), KeyFile.class);
        } catch (IOException e) {
            throw unavailable(e);
        }
        if (parsed == null || parsed.current() <= 0 || parsed.keys() == null || parsed.keys().isEmpty()
                || !parsed.keys().containsKey(parsed.current())) {
            throw unavailable(null);
        }
        for (Map.Entry<Integer, String> entry : parsed.keys().entrySet()) {
            if (entry.getKey() == null || entry.getKey() <= 0) throw unavailable(null);
            decodeKey(entry.getValue());
        }
        return new KeyFile(parsed.current(), Collections.unmodifiableMap(parsed.keys()));
    }

    private long credentialRowCount() {
        if (activeService == null && pendingService == null) return 0;
        try {
            long active = activeService == null ? 0 : activeService.count();
            long pending = pendingService == null ? 0 : pendingService.count();
            return active + pending;
        } catch (RuntimeException e) {
            // 计数失败不能被误当成“没有凭据”从而生成新钥掩盖丢失。
            log.error("读取 2FA 凭据数量失败，拒绝自动生成主密钥");
            throw unavailable(e);
        }
    }

    private static byte[] decodeKey(String encoded) {
        if (encoded == null) throw unavailable(null);
        try {
            byte[] key = Base64.getDecoder().decode(encoded);
            if (key.length != KEY_BYTES) throw unavailable(null);
            return key;
        } catch (IllegalArgumentException e) {
            throw unavailable(e);
        }
    }

    private static void validateAadPart(String value) {
        if (value == null || value.isBlank() || value.indexOf('|') >= 0) {
            throw new IllegalArgumentException("双因素密文上下文非法");
        }
    }

    private static byte[] aad(String account, String credentialId, String purpose) {
        return ("alogin:2fa:v1|" + purpose + "|" + account + "|" + credentialId).getBytes(StandardCharsets.UTF_8);
    }

    private static ApiException unavailable(Throwable cause) {
        return cause == null ? ApiException.of(ErrorCode.TWO_FACTOR_UNAVAILABLE)
                : ApiException.causedBy(ErrorCode.TWO_FACTOR_UNAVAILABLE, cause);
    }

    private void writeAtomically(KeyFile content) throws IOException {
        Path target = file.toAbsolutePath().normalize();
        Path dir = target.getParent();
        if (dir == null) throw new IOException("密钥文件路径没有父目录");
        Files.createDirectories(dir);
        byte[] bytes = (MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(content)
                + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
        Path temp = Files.createTempFile(dir, "two-factor-keys-", ".json.tmp");
        try {
            restrictPermissions(temp);
            Files.write(temp, bytes, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void restrictPermissions(Path path) {
        try {
            Set<String> views = FileSystems.getDefault().supportedFileAttributeViews();
            if (views.contains("posix")) Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("双因素密钥文件权限收紧失败（继续）：{}", path);
        }
    }

    private void withFileLock(IoAction action) throws IOException {
        Path lockFile = file.resolveSibling(file.getFileName() + ".lock");
        Files.createDirectories(lockFile.toAbsolutePath().normalize().getParent());
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock fileLock = channel.lock();
            try {
                action.run();
            } finally {
                fileLock.release();
            }
        }
    }

    static Path resolvePath(String fileName) {
        Path configured = Path.of(fileName);
        if (configured.isAbsolute()) return configured.normalize();
        String appName = Solon.cfg().appName();
        if (appName == null || appName.isBlank()) appName = "ALogin";
        String relative = appName + File.separator + fileName;
        URL external = ResourceUtil.getResourceByFile("./" + relative);
        if (external != null) {
            try {
                return Path.of(external.toURI()).toAbsolutePath().normalize();
            } catch (Exception e) {
                log.warn("解析双因素密钥文件路径失败，回退运行目录相对路径：{}", relative);
            }
        }
        return Path.of(relative).toAbsolutePath().normalize();
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }

    public record EncryptedSecret(byte[] ciphertext, int keyVersion) {
    }

    /**
     * 主密钥文件格式：{"current":1,"keys":{"1":"<Base64 32 字节>"}}。为未来版本化预留多版本表。
     */
    public record KeyFile(int current, Map<Integer, String> keys) {
    }
}
