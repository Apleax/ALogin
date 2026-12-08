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
