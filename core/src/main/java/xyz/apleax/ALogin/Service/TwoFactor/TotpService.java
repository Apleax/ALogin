package xyz.apleax.ALogin.Service.TwoFactor;

import cn.dev33.satoken.secure.totp.SaTotpTemplate;
import cn.dev33.satoken.secure.SaBase32Util;
import org.noear.solon.annotation.Managed;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.OptionalLong;

/**
 * RFC 6238 TOTP 编排：复用 Sa-Token 的 Base32 与随机密钥生成，按固定参数自行计算 HMAC 动态码。
 * Sa-Token 自带校验只返回布尔值，不能告知命中的时间步，也无法做单次消费与防重放。
 * 自算 HOTP 的另一原因：1.46.0 实际编译产物中带时间参数的生成方法为 protected，不能从业务包调用。
 *
 * @author Apleax
 */
@Managed
public class TotpService {
    public static final int TIME_STEP_SECONDS = 30;
    public static final int DIGITS = 6;
    public static final int SECRET_BYTES = 20;
    public static final int WINDOW_STEPS = 1;
    private static final String ALGORITHM_HMAC = "HmacSHA1";

    private final SaTotpTemplate template = new SaTotpTemplate(
            TIME_STEP_SECONDS, DIGITS, ALGORITHM_HMAC, SECRET_BYTES);
    private final Clock clock;

    public TotpService() {
        this(Clock.systemUTC());
    }

    /**
     * 测试用显式时钟；生产由无参构造使用系统 UTC 时钟。
     */
    private TotpService(Clock clock) {
        this.clock = clock;
    }

    public static TotpService forTest(Clock clock) {
        return new TotpService(clock);
    }

    public String newSecret() {
        return template.generateSecretKey();
    }

    public long currentStep() {
        return Math.floorDiv(clock.instant().getEpochSecond(), TIME_STEP_SECONDS);
    }

    /**
     * 校验 6 位动态码。只接受当前时间步及前后各一步，且命中步必须大于上次已消费步。
     * 多个窗口同时命中时选择最大的时间步；比较使用常量时间。
     *
     * @return 命中的时间步；格式错误、窗口外、已消费均返回 empty
     */
    public OptionalLong verify(String secret, String code, long lastUsedStep) {
        if (secret == null || !isSixDigits(code)) return OptionalLong.empty();
        String normalized = code.trim();
        long current = currentStep();
        byte[] supplied = normalized.getBytes(StandardCharsets.US_ASCII);
        for (int offset = WINDOW_STEPS; offset >= -WINDOW_STEPS; offset--) {
            long step = current + offset;
            if (step < 0 || step <= lastUsedStep) continue;
            String candidate = codeAt(secret, step);
            if (MessageDigest.isEqual(candidate.getBytes(StandardCharsets.US_ASCII), supplied)) {
                return OptionalLong.of(step);
            }
        }
        return OptionalLong.empty();
    }

    /**
     * 生成指定时间步的 6 位码；仅用于校验/测试，不写日志。
     */
    public String codeAt(String secret, long step) {
        try {
            byte[] key = SaBase32Util.decodeStringToBytes(secret);
            byte[] counter = ByteBuffer.allocate(8).putLong(step).array();
            Mac mac = Mac.getInstance(ALGORITHM_HMAC);
            mac.init(new SecretKeySpec(key, ALGORITHM_HMAC));
            byte[] hash = mac.doFinal(counter);
            int offset = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[offset] & 0x7F) << 24)
                    | ((hash[offset + 1] & 0xFF) << 16)
                    | ((hash[offset + 2] & 0xFF) << 8)
                    | (hash[offset + 3] & 0xFF);
            return String.format("%0" + DIGITS + "d", binary % 1_000_000);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TOTP 生成失败", e);
        }
    }

    /**
     * 生成标准 otpauth URI：签发者取 ServerName，账号标签用邮箱，显式声明 SHA1/6 位/30 秒。
     */
    public String otpauthUri(String issuer, String accountLabel, String secret) {
        String safeIssuer = issuer == null || issuer.isBlank() ? "ALogin" : issuer.trim();
        String label = encode(safeIssuer) + ":" + encode(accountLabel == null ? "" : accountLabel.trim());
        return "otpauth://totp/" + label
                + "?secret=" + encode(secret)
                + "&issuer=" + encode(safeIssuer)
                + "&algorithm=SHA1&digits=" + DIGITS + "&period=" + TIME_STEP_SECONDS;
    }

    private static boolean isSixDigits(String code) {
        if (code == null) return false;
        String value = code.trim();
        if (value.length() != DIGITS) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
