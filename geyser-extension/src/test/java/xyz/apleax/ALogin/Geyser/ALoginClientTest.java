package xyz.apleax.ALogin.Geyser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ALoginClient 的票据接口: 用 JDK 自带 HttpServer 作桩, 校验请求方法/路径/JSON 与响应解析
 *
 * @author Apleax
 */
class ALoginClientTest {

    @Test
    void handoffPostsExpectedRequest() throws Exception {
        try (Stub stub = new Stub("{\"code\":200,\"data\":true}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, new TestExtensionLogger());

            assertTrue(client.handoff("2535412345678901", "test-token", "main"));

            assertEquals("POST", stub.method());
            assertEquals("/api/internal/bedrock/Handoff", stub.path());
            JsonObject body = JsonParser.parseString(stub.body()).getAsJsonObject();
            assertEquals("2535412345678901", body.get("xuid").getAsString());
            assertEquals("test-token", body.get("token").getAsString());
            assertEquals("main", body.get("serverId").getAsString());
        }
    }

    @Test
    void handoffReturnsFalseWhenDataIsNotTrue() throws Exception {
        try (Stub stub = new Stub("{\"code\":200,\"data\":false}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, new TestExtensionLogger());

            assertFalse(client.handoff("1", "test-token", "main"));
        }
    }

    @Test
    void handoffReturnsFalseOnErrorCode() throws Exception {
        TestExtensionLogger logger = new TestExtensionLogger();
        try (Stub stub = new Stub("{\"code\":401011,\"description\":\"登录令牌已失效，请重新登录\"}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, logger);

            assertFalse(client.handoff("1", "test-token", "main"));
            assertTrue(logger.warnings().stream().anyMatch(message -> message.contains("登录令牌已失效")));
        }
    }

    @Test
    void consumeHandoffPostsExpectedRequestAndReturnsToken() throws Exception {
        try (Stub stub = new Stub("{\"code\":200,\"data\":\"test-token\"}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, new TestExtensionLogger());

            assertEquals("test-token", client.consumeHandoff("2535412345678901", "main"));

            assertEquals("POST", stub.method());
            assertEquals("/api/internal/bedrock/ConsumeHandoff", stub.path());
            JsonObject body = JsonParser.parseString(stub.body()).getAsJsonObject();
            assertEquals("2535412345678901", body.get("xuid").getAsString());
            assertEquals("main", body.get("serverId").getAsString());
            assertFalse(body.has("token"));
        }
    }

    @Test
    void consumeHandoffReturnsNullOnErrorCode() throws Exception {
        TestExtensionLogger logger = new TestExtensionLogger();
        try (Stub stub = new Stub("{\"code\":404012,\"description\":\"登录交接票据不存在或已过期，请从登录服重新进入\"}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, logger);

            assertNull(client.consumeHandoff("1", "main"));
            assertTrue(logger.warnings().stream().anyMatch(message -> message.contains("票据不存在")));
        }
    }

    @Test
    void consumeHandoffReturnsNullWhenDataIsNotAString() throws Exception {
        try (Stub stub = new Stub("{\"code\":200,\"data\":{}}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, new TestExtensionLogger());

            assertNull(client.consumeHandoff("1", "main"));
        }
    }

    @Test
    void sendsConfiguredExtraHeader() throws Exception {
        try (Stub stub = new Stub("{\"code\":200,\"data\":\"test-token\"}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(),
                    new Settings.Header("X-ALogin-Key", "test-secret"), new TestExtensionLogger());

            assertEquals("test-token", client.consumeHandoff("1", "main"));

            assertEquals("test-secret", stub.header("X-ALogin-Key"));
            assertEquals("application/json; charset=UTF-8", stub.header("Content-Type"));
        }
    }

    @Test
    void loginStillParsesTokenValue() throws Exception {
        try (Stub stub = new Stub("{\"code\":200,\"data\":{\"tokenValue\":\"web-token\"}}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, new TestExtensionLogger());

            ALoginClient.Result result = client.login("player@example.com", "password");

            assertTrue(result.success());
            assertEquals("web-token", result.token());
            assertEquals("/api/web/account/Login", stub.path());
            JsonObject body = JsonParser.parseString(stub.body()).getAsJsonObject();
            assertEquals("Email", body.get("type").getAsString());
            assertEquals("player@example.com", body.get("email").getAsString());
        }
    }

    @Test
    void loginParsesTwoFactorChallenge() throws Exception {
        TestExtensionLogger logger = new TestExtensionLogger();
        try (Stub stub = new Stub("{\"code\":401015,\"description\":\"请输入动态令牌\","
                + "\"data\":{\"challengeToken\":\"challenge-secret\",\"expiresAt\":1790000000123}}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, logger);

            ALoginClient.Result result = client.login("player@example.com", "password");

            assertFalse(result.success());
            assertTrue(result.twoFactorRequired());
            assertNull(result.token());
            assertEquals(401015, result.code());
            assertEquals("请输入动态令牌", result.message());
            assertEquals("challenge-secret", result.challengeToken());
            assertEquals(1790000000123L, result.expiresAt());
            assertEquals("POST", stub.method());
            assertEquals("/api/web/account/Login", stub.path());
            assertNoLogContains(logger, "challenge-secret", "password");
        }
    }

    @Test
    void loginTwoFactorRequiredWithoutChallengeStaysOrdinaryFailure() throws Exception {
        try (Stub stub = new Stub("{\"code\":401015,\"description\":\"请输入动态令牌\",\"data\":{}}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, new TestExtensionLogger());

            ALoginClient.Result result = client.login("player@example.com", "password");

            assertFalse(result.success());
            assertFalse(result.twoFactorRequired());
            assertEquals(401015, result.code());
            assertEquals("请输入动态令牌", result.message());
            assertNull(result.challengeToken());
            assertEquals(0L, result.expiresAt());
        }
    }

    @Test
    void loginRetainsBusinessErrorCode() throws Exception {
        try (Stub stub = new Stub("{\"code\":401005,\"description\":\"邮箱或密码错误\"}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, new TestExtensionLogger());

            ALoginClient.Result result = client.login("player@example.com", "wrong-password");

            assertFalse(result.success());
            assertFalse(result.twoFactorRequired());
            assertEquals(401005, result.code());
            assertEquals("邮箱或密码错误", result.message());
            assertNull(result.token());
        }
    }

    @Test
    void autoLoginByXuidStillPostsExpectedRequestAndParsesTokenValue() throws Exception {
        try (Stub stub = new Stub("{\"code\":200,\"data\":{\"tokenValue\":\"xuid-token\"}}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, new TestExtensionLogger());

            ALoginClient.Result result = client.autoLoginByXuid("2535412345678901", "BedrockPlayer");

            assertTrue(result.success());
            assertEquals("xuid-token", result.token());
            assertEquals(200, result.code());
            assertEquals("/api/internal/bedrock/AutoLogin", stub.path());
            JsonObject body = JsonParser.parseString(stub.body()).getAsJsonObject();
            assertEquals("2535412345678901", body.get("xuid").getAsString());
            assertEquals("BedrockPlayer", body.get("name").getAsString());
        }
    }

    @Test
    void verifyTwoFactorPostsExpectedRequestAndReturnsToken() throws Exception {
        TestExtensionLogger logger = new TestExtensionLogger();
        try (Stub stub = new Stub("{\"code\":200,\"data\":{\"tokenValue\":\"web-token\"}}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(),
                    new Settings.Header("X-ALogin-Key", "test-secret"), logger);

            ALoginClient.Result result = client.verifyTwoFactor("challenge-token-for-verify", "654321");

            assertTrue(result.success());
            assertFalse(result.twoFactorRequired());
            assertEquals("web-token", result.token());
            assertEquals(200, result.code());
            assertNull(result.message());
            assertNull(result.challengeToken());
            assertEquals("POST", stub.method());
            assertEquals("/api/web/account/Login/TwoFactor", stub.path());
            JsonObject body = JsonParser.parseString(stub.body()).getAsJsonObject();
            assertEquals("challenge-token-for-verify", body.get("challengeToken").getAsString());
            assertEquals("654321", body.get("code").getAsString());
            assertEquals(2, body.size());
            assertEquals("test-secret", stub.header("X-ALogin-Key"));
            assertEquals("application/json; charset=UTF-8", stub.header("Content-Type"));
            assertNoLogContains(logger, "challenge-token-for-verify", "654321");
        }
    }

    @Test
    void verifyTwoFactorRetainsInvalidCode() throws Exception {
        TestExtensionLogger logger = new TestExtensionLogger();
        try (Stub stub = new Stub("{\"code\":401016,\"description\":\"动态令牌错误或已失效\"}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, logger);

            ALoginClient.Result result = client.verifyTwoFactor("challenge-token-for-verify", "111111");

            assertFalse(result.success());
            assertEquals(401016, result.code());
            assertEquals("动态令牌错误或已失效", result.message());
            assertNull(result.token());
            assertEquals("/api/web/account/Login/TwoFactor", stub.path());
            assertNoLogContains(logger, "challenge-token-for-verify", "111111");
        }
    }

    @Test
    void verifyTwoFactorRetainsThrottleCodeAndServerDescription() throws Exception {
        TestExtensionLogger logger = new TestExtensionLogger();
        try (Stub stub = new Stub("{\"code\":429005,\"description\":\"动态令牌尝试过多，请 2 分钟后重试\","
                + "\"data\":{\"retryAfterSeconds\":90}}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, logger);

            ALoginClient.Result result = client.verifyTwoFactor("challenge-token-for-verify", "222222");

            assertFalse(result.success());
            assertEquals(429005, result.code());
            assertEquals("动态令牌尝试过多，请 2 分钟后重试", result.message());
            assertNull(result.token());
            assertNoLogContains(logger, "challenge-token-for-verify", "222222");
        }
    }

    @Test
    void verifyTwoFactorRetainsUnavailableCodeAndServerDescription() throws Exception {
        TestExtensionLogger logger = new TestExtensionLogger();
        try (Stub stub = new Stub("{\"code\":503030,\"description\":\"双因素验证服务暂不可用，请稍后重试\"}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, logger);

            ALoginClient.Result result = client.verifyTwoFactor("challenge-token-for-verify", "333333");

            assertFalse(result.success());
            assertEquals(503030, result.code());
            assertEquals("双因素验证服务暂不可用，请稍后重试", result.message());
            assertNull(result.token());
            assertNoLogContains(logger, "challenge-token-for-verify", "333333");
        }
    }

    @Test
    void verifyTwoFactorTreatsSuccessWithoutTokenAsFailure() throws Exception {
        try (Stub stub = new Stub("{\"code\":200,\"data\":{}}")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, new TestExtensionLogger());

            ALoginClient.Result result = client.verifyTwoFactor("challenge-token-for-verify", "444444");

            assertFalse(result.success());
            assertEquals(200, result.code());
            assertEquals("登录失败", result.message());
            assertNull(result.token());
        }
    }

    @Test
    void verifyTwoFactorNonJsonResponseNeverLogsSecrets() throws Exception {
        TestExtensionLogger logger = new TestExtensionLogger();
        try (Stub stub = new Stub("<html>gateway error</html>")) {
            ALoginClient client = new ALoginClient(stub.baseUrl(), null, logger);

            ALoginClient.Result result = client.verifyTwoFactor("challenge-token-for-verify", "555555");

            assertFalse(result.success());
            assertEquals(0, result.code());
            assertEquals("认证服务返回异常, 请联系管理员", result.message());
            assertTrue(logger.errors().stream().anyMatch(message -> message.contains("non-JSON response")));
            assertNoLogContains(logger, "challenge-token-for-verify", "555555");
        }
    }

    private static void assertNoLogContains(TestExtensionLogger logger, String... secrets) {
        List<String> messages = new ArrayList<>();
        messages.addAll(logger.infos());
        messages.addAll(logger.warnings());
        messages.addAll(logger.errors());
        messages.addAll(logger.debugs());
        for (String message : messages) {
            for (String secret : secrets) {
                assertFalse(message.contains(secret), "log leaked sensitive value: " + message);
            }
        }
    }

    /**
     * JDK HttpServer 桩: 固定响应, 记录最后一次请求
     */
    private static final class Stub implements AutoCloseable {
        private final HttpServer server;
        private final AtomicReference<String> method = new AtomicReference<>();
        private final AtomicReference<String> path = new AtomicReference<>();
        private final AtomicReference<String> body = new AtomicReference<>();
        private final AtomicReference<String> aloginKey = new AtomicReference<>();
        private final AtomicReference<String> contentType = new AtomicReference<>();
        private final String responseJson;

        Stub(String responseJson) throws IOException {
            this.responseJson = responseJson;
            this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            this.server.createContext("/", exchange -> {
                method.set(exchange.getRequestMethod());
                path.set(exchange.getRequestURI().getPath());
                body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                aloginKey.set(exchange.getRequestHeaders().getFirst("X-ALogin-Key"));
                contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                byte[] payload = this.responseJson.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(payload);
                }
            });
            this.server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        String method() {
            return method.get();
        }

        String path() {
            return path.get();
        }

        String body() {
            return body.get();
        }

        String header(String name) {
            return "X-ALogin-Key".equals(name) ? aloginKey.get() : contentType.get();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
