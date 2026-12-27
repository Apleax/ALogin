package xyz.apleax.ALogin.Util;

import com.fasterxml.jackson.core.JsonProcessingException;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;

/**
 * 异常链工具。
 */
public final class ErrorUtils {
    /**
     * 最大穿透深度
     */
    private static final int MAX_DEPTH = 16;
    /**
     * 框架参数绑定失败文案的可识别片段（Solon：{@code Parameter change failed: xyz.apleax...::Method@vo}）
     */
    private static final String[] FRAMEWORK_PARAM_MARKERS = {"Parameter change failed", "xyz.apleax"};

    private ErrorUtils() {
    }

    /**
     * 净化框架生成的参数错误文案（红队 B#2：空 body 时 Solon 的 {@code Parameter change failed:
     * xyz.apleax.ALogin.Controller.Account::Login@loginVO} 会把内部包/类/方法/VO 名泄漏给客户端）。
     * <p>
     * 只替换可识别的框架文案；注解校验的中文消息（如"邮箱不能为空"）与业务文案原样保留。
     *
     * @param message 原始 message（可空）
     * @return 可安全返回给客户端的文案（永不返回 null/空串）
     */
    public static String sanitizeParamMessage(String message) {
        if (message == null || message.isBlank()) return ErrorCode.PARAM_INVALID.message();
        String trimmed = message.trim();
        for (String marker : FRAMEWORK_PARAM_MARKERS) {
            if (trimmed.contains(marker)) return ErrorCode.PARAM_INVALID.message();
        }
        return trimmed;
    }

    /**
     * 沿 cause 链找 ApiException，找不到返回 null；穿透 Dami LPC 的包装。
     */
    public static ApiException findApiException(Throwable t) {
        Throwable current = t;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            if (current instanceof ApiException e) return e;
            Throwable cause = current.getCause();
            if (cause == current) break;
            current = cause;
        }
        return null;
    }

    /**
     * 沿 cause 链找指定类型异常，找不到返回 null。
     */
    public static <T extends Throwable> T findCause(Throwable t, Class<T> type) {
        Throwable current = t;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            if (type.isInstance(current)) return type.cast(current);
            Throwable cause = current.getCause();
            if (cause == current) break;
            current = cause;
        }
        return null;
    }

    /**
     * cause 链里是否有 Jackson 解析/类型错误。
     */
    public static boolean isJsonMappingError(Throwable t) {
        Throwable current = t;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            if (current instanceof JsonProcessingException) return true;
            Throwable cause = current.getCause();
            if (cause == current) break;
            current = cause;
        }
        return false;
    }
}
