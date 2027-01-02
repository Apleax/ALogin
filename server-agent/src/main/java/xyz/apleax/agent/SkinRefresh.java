package xyz.apleax.agent;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 后端下发的皮肤刷新数据（textures 属性），无回执。
 * <p>
 * 校验与长度上限集中在这里：Paper 的 {@code ProfileProperty} 构造要求 value 不超过 32767、
 * signature 不超过 1024，两端共用同一套上限，非法帧直接丢弃而不是等到平台 API 抛异常。
 *
 * @author Apleax
 */
public record SkinRefresh(UUID playerUuid, String value, String signature) {
    public static final String FRAME_TYPE = "skin-refresh";
    public static final String TEXTURES_PROPERTY = "textures";
    /** 整帧 JSON 长度上限，足够容纳上限内的 value/signature 与帧字段 */
    public static final int MAX_FRAME_LENGTH = 40_960;
    /** 与 Paper ProfileProperty 的校验上限一致 */
    public static final int MAX_VALUE_LENGTH = 32_767;
    /** 与 Paper ProfileProperty 的校验上限一致 */
    public static final int MAX_SIGNATURE_LENGTH = 1_024;
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    public SkinRefresh {
        Objects.requireNonNull(playerUuid, "playerUuid");
        if (!isValidField(value, MAX_VALUE_LENGTH)) throw new IllegalArgumentException("invalid value");
        if (!isValidField(signature, MAX_SIGNATURE_LENGTH)) throw new IllegalArgumentException("invalid signature");
    }

    /**
     * 从帧的 data 对象解析；非对象、缺字段、字段非字符串、空值、超长或 UUID 非法时返回 {@code null}
     */
    public static SkinRefresh fromData(Object data) {
        if (!(data instanceof Map<?, ?> map)) return null;
        if (!(map.get("playerUuid") instanceof String uuidText)
                || !(map.get("value") instanceof String value)
                || !(map.get("signature") instanceof String signature)) {
            return null;
        }
        UUID playerUuid = parseUuid(uuidText);
        if (playerUuid == null
                || !isValidField(value, MAX_VALUE_LENGTH)
                || !isValidField(signature, MAX_SIGNATURE_LENGTH)) {
            return null;
        }
        return new SkinRefresh(playerUuid, value, signature);
    }

    private static UUID parseUuid(String text) {
        if (!UUID_PATTERN.matcher(text).matches()) return null;
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isValidField(String text, int maxLength) {
        return text != null && !text.isBlank() && text.length() <= maxLength;
    }

    @Override
    public String toString() {
        return "SkinRefresh[playerUuid=" + playerUuid + ", value=<redacted>, signature=<redacted>]";
    }
}
