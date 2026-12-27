package xyz.apleax.ALogin.Geyser;

import com.google.gson.*;
import org.geysermc.geyser.api.extension.ExtensionLogger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 调用 ALogin 的 HTTP 接口: 密码登录换取 sa-token, 基岩版 XUID 的免密登录与绑定, 以及登录交接票据的签发与消费
 *
 * @author Apleax
 */
final class ALoginClient {
    /** 业务成功码 */
    static final int CODE_OK = 200;
    /** 密码正确但账号已开启双因素验证: data 携带 challengeToken/expiresAt */
    static final int CODE_TWO_FACTOR_REQUIRED = 401015;
    /** 第二步动态码错误或挑战已失效 */
    static final int CODE_TWO_FACTOR_INVALID = 401016;
    /** 第二步尝试次数过多, data.retryAfterSeconds 给出冷却秒数 */
    static final int CODE_TWO_FACTOR_THROTTLED = 429005;
    /** 第二步依赖的动态令牌服务暂不可用 */
    static final int CODE_TWO_FACTOR_UNAVAILABLE = 503030;
    private static final Gson GSON = new Gson();
    /**
     * 所有玩家共用的连接池（固定 HTTP/1.1）
     */
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    /** 普通登录接口的响应超时 */
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);
    /** 票据签发/消费在 Geyser 线程上有玩家等待, 用短超时 */
    private static final Duration HANDOFF_TIMEOUT = Duration.ofMillis(1500);

    private final String baseUrl;
    private final Settings.Header extraHeader;
    private final ExtensionLogger logger;

    ALoginClient(String baseUrl, Settings.Header extraHeader, ExtensionLogger logger) {
        this.baseUrl = baseUrl.replaceFirst("/+$", "");
        this.extraHeader = extraHeader;
        this.logger = logger;
    }

    /**
     * 用邮箱密码登录, 返回的 token 供进服 cookie 使用
     */
    Result login(String email, String password) {
        return login("/api/web/account/Login", GSON.toJson(Map.of(
                "type", "Email",
                "email", email,
                "password", password)), "登录");
    }

    /**
     * 已绑定 XUID 的免密登录
     */
    Result autoLoginByXuid(String xuid, String name) {
        return login("/api/internal/bedrock/AutoLogin", GSON.toJson(Map.of(
                "xuid", xuid,
                "name", name == null ? "" : name)), "免密登录");
    }

    /**
     * 双因素登录第二步: 用密码阶段签发的挑战与 6 位动态码换 sa-token
     * <p>
     * 挑战与动态码只放在请求体里, 不写日志; 请求头与普通登录一致。
     */
    Result verifyTwoFactor(String challengeToken, String code) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("challengeToken", challengeToken);
        payload.put("code", code);
        // 复用既有“登录”失败兜底文案，避免在客户端自创未确认的玩家可见提示。
        return login("/api/web/account/Login/TwoFactor", GSON.toJson(payload), "登录");
    }

    /**
     * 把 XUID 绑定到 token 对应的账号（失败只记日志）
     */
    boolean bindXuid(String token, String xuid, String name) {
        JsonObject body;
        try {
            body = post("/api/internal/bedrock/Bind", GSON.toJson(Map.of(
                    "token", token,
                    "xuid", xuid,
                    "name", name == null ? "" : name)), DEFAULT_TIMEOUT);
        } catch (Exception e) {
            logger.warning("调用 ALogin 绑定接口失败(" + xuid + "): " + e.getMessage());
            return false;
        }
        if (body == null) {
            logger.warning("绑定基岩版 XUID 失败(" + xuid + "): 认证服务返回异常");
            return false;
        }
        if (isOk(body)) {
            logger.info("已绑定基岩版 XUID: " + xuid + " -> " + name);
            return true;
        }
        logger.warning("绑定基岩版 XUID 失败(" + xuid + "): " + message(body, "未知原因"));
        return false;
    }

    /**
     * 签发票据: 把登录侧换到的 token 交给游戏侧消费（一次性, 短超时）
     *
     * @return true 表示 ALogin 已记录该票据
     */
    boolean handoff(String xuid, String token, String serverId) {
        JsonObject body;
        try {
            body = post("/api/internal/bedrock/Handoff", GSON.toJson(Map.of(
                    "xuid", xuid,
                    "token", token,
                    "serverId", serverId)), HANDOFF_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warning("签发基岩版登录交接被中断(" + xuid + ")");
            return false;
        } catch (Exception e) {
            logger.error("签发基岩版登录交接失败(" + xuid + "): " + e.getMessage());
            return false;
        }
        if (body == null) {
            logger.warning("签发基岩版登录交接失败(" + xuid + "): 认证服务返回异常");
            return false;
        }
        if (!isOk(body)) {
            logger.warning("签发基岩版登录交接失败(" + xuid + "): " + message(body, "未知原因"));
            return false;
        }
        JsonElement data = body.get("data");
        boolean accepted = data != null && data.isJsonPrimitive() && data.getAsJsonPrimitive().isBoolean()
                && data.getAsBoolean();
        if (!accepted) {
            logger.warning("签发基岩版登录交接失败(" + xuid + "): 认证服务未确认");
        }
        return accepted;
    }

    /**
     * 消费票据: 游戏侧用 xuid + serverId 换回登录侧签发的 token（一次性, 短超时）
     *
     * @return token; 票据不存在/已过期/已消费或调用失败时返回 null
     */
    String consumeHandoff(String xuid, String serverId) {
        JsonObject body;
        try {
            body = post("/api/internal/bedrock/ConsumeHandoff", GSON.toJson(Map.of(
                    "xuid", xuid,
                    "serverId", serverId)), HANDOFF_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warning("消费基岩版登录交接被中断(" + xuid + ")");
            return null;
        } catch (Exception e) {
            logger.error("消费基岩版登录交接失败(" + xuid + "): " + e.getMessage());
            return null;
        }
        if (body == null) {
            logger.warning("消费基岩版登录交接未命中(" + xuid + "): 认证服务返回异常");
            return null;
        }
        if (!isOk(body)) {
            logger.warning("消费基岩版登录交接未命中(" + xuid + "): " + message(body, "未知原因"));
            return null;
        }
        JsonElement data = body.get("data");
        if (data != null && data.isJsonPrimitive() && data.getAsJsonPrimitive().isString()) {
            String token = data.getAsString();
            if (token != null && !token.isBlank()) return token;
        }
        logger.warning("消费基岩版登录交接未命中(" + xuid + "): 认证服务未返回 token");
        return null;
    }

    /**
     * 调用 ALogin 并取出 data 作为 token(登录/免密登录共用)
     */
    private Result login(String path, String jsonBody, String action) {
        JsonObject body;
        try {
            body = post(path, jsonBody, DEFAULT_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.failure(action + "请求被中断, 请重试");
        } catch (Exception e) {
            logger.error("Failed to " + path + " through ALogin: " + e.getMessage());
            return Result.failure("无法连接认证服务, 请稍后再试");
        }
        if (body == null) return Result.failure("认证服务返回异常, 请联系管理员");
        int code = codeOf(body);
        if (code == CODE_OK) {
            String token = tokenOf(body);
            if (token != null && !token.isBlank()) return new Result(token, null, code, null, 0L);
        }
        String failureMessage = message(body, action + "失败");
        if (code == CODE_TWO_FACTOR_REQUIRED) {
            JsonObject data = dataObject(body);
            String challengeToken = stringMember(data, "challengeToken");
            long expiresAt = longMember(data, "expiresAt");
            if (challengeToken != null && !challengeToken.isBlank() && expiresAt > 0) {
                return new Result(null, failureMessage, code, challengeToken, expiresAt);
            }
        }
        return new Result(null, failureMessage, code, null, 0L);
    }

    /**
     * 发起一次 JSON POST 并解析响应
     *
     * @param timeout 响应超时
     * @throws Exception 传输层异常（网络/中断）
     */
    private JsonObject post(String path, String jsonBody, Duration timeout) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(timeout)
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("Accept", "application/json");
        if (extraHeader != null) builder.header(extraHeader.name(), extraHeader.value());
        HttpResponse<String> response = HTTP_CLIENT.send(
                builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonObject body = parseObject(response.body());
        if (body == null) {
            logger.error("ALogin returned a non-JSON response (HTTP " + response.statusCode() + ") from "
                    + baseUrl + path + ": " + snippet(response.body()));
        }
        return body;
    }

    private static boolean isOk(JsonObject body) {
        return codeOf(body) == CODE_OK;
    }

    /**
     * 读取业务码; 缺失或非数字时返回 0(视为传输层/响应异常)
     */
    private static int codeOf(JsonObject body) {
        JsonElement code = body.get("code");
        if (code == null || !code.isJsonPrimitive() || !code.getAsJsonPrimitive().isNumber()) return 0;
        try {
            return code.getAsInt();
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 取出登录成功响应里的 token: data 可以是 SaTokenInfo 对象(tokenValue)或纯字符串
     */
    private static String tokenOf(JsonObject body) {
        JsonElement data = body.get("data");
        if (data == null) return null;
        if (data.isJsonObject()) {
            JsonElement tokenValue = data.getAsJsonObject().get("tokenValue");
            if (tokenValue != null && tokenValue.isJsonPrimitive() && tokenValue.getAsJsonPrimitive().isString())
                return tokenValue.getAsString();
            return null;
        }
        if (data.isJsonPrimitive() && data.getAsJsonPrimitive().isString()) return data.getAsString();
        return null;
    }

    private static JsonObject dataObject(JsonObject body) {
        JsonElement data = body.get("data");
        return data != null && data.isJsonObject() ? data.getAsJsonObject() : null;
    }

    private static String stringMember(JsonObject object, String name) {
        if (object == null) return null;
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return null;
        return value.getAsString();
    }

    private static long longMember(JsonObject object, String name) {
        if (object == null) return 0L;
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return 0L;
        try {
            return value.getAsLong();
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String message(JsonObject body, String fallback) {
        JsonElement desc = body.get("description");
        if (desc != null && desc.isJsonPrimitive() && desc.getAsJsonPrimitive().isString()) {
            String text = desc.getAsString();
            if (text != null && !text.isBlank()) return text;
        }
        return fallback;
    }

    private static JsonObject parseObject(String body) {
        try {
            JsonElement element = JsonParser.parseString(body);
            return element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (JsonParseException e) {
            return null;
        }
    }

    private static String snippet(String body) {
        String text = body.strip();
        return text.length() <= 200 ? text : text.substring(0, 200) + "...";
    }

    /**
     * 登录/双因素验证的解析结果
     *
     * @param token          成功时的 sa-token(登录/免密/第二步成功)
     * @param message        失败时的服务端描述或客户端兜底文案
     * @param code           业务码; 网络/解析失败为 0
     * @param challengeToken 401015 时密码阶段签发的短期挑战, 其余情况为 null(不写日志)
     * @param expiresAt      挑战过期时间(epoch 毫秒), 仅 401015 有效
     */
    record Result(String token, String message, int code, String challengeToken, long expiresAt) {
        Result(String token, String message) {
            this(token, message, token != null ? CODE_OK : 0, null, 0L);
        }

        static Result failure(String message) {
            return new Result(null, message, 0, null, 0L);
        }

        boolean success() {
            return token != null;
        }

        /**
         * 是否需要进入双因素第二步; 缺少挑战或过期时间的畸形 401015 不进入
         */
        boolean twoFactorRequired() {
            return code == CODE_TWO_FACTOR_REQUIRED && challengeToken != null && !challengeToken.isBlank()
                    && expiresAt > 0;
        }
    }
}
