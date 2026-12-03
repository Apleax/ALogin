package xyz.apleax.agent;

import com.google.gson.Gson;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 与后端保持一条 WebSocket 连接，断线自动重连
 *
 * @author Apleax
 */
public final class AgentClient {
    private static final Gson GSON = new Gson();
    private static final long MAX_BACKOFF_MILLIS = 60_000L;

    private final URI uri;
    private final Map<String, Object> hello;
    private final Consumer<String> log;
    private final HttpClient httpClient;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean connecting = new AtomicBoolean();
    private final AtomicBoolean waitingReconnect = new AtomicBoolean();
    private volatile WebSocket socket;
    private volatile long backoffMillis = 1_000L;

    public AgentClient(String backend, Map<String, Object> hello, Consumer<String> log) {
        this.uri = URI.create(backend);
        this.hello = hello;
        this.log = log;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ALoginAgent");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 建立连接并开启心跳
     */
    public void start() {
        connect();
        scheduler.scheduleWithFixedDelay(this::ping, 15, 15, TimeUnit.SECONDS);
    }

    /**
     * 上报一次指标
     */
    public void sendMetrics(Map<String, Object> metrics) {
        send("metrics", metrics);
    }

    private void connect() {
        if (!connecting.compareAndSet(false, true)) return;
        httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(uri, new Handler())
                .whenComplete((webSocket, error) -> {
                    connecting.set(false);
                    if (error != null) {
                        log.accept("连接后端失败: " + error.getMessage());
                        reconnect();
                    }
                });
    }

    private void reconnect() {
        if (!waitingReconnect.compareAndSet(false, true)) return;
        long delay = backoffMillis;
        backoffMillis = Math.min(backoffMillis * 2, MAX_BACKOFF_MILLIS);
        long jitter = ThreadLocalRandom.current().nextLong(1_000L);
        scheduler.schedule(() -> {
            waitingReconnect.set(false);
            connect();
        }, delay + jitter, TimeUnit.MILLISECONDS);
    }

    private void ping() {
        WebSocket webSocket = socket;
        if (webSocket == null) return;
        webSocket.sendPing(ByteBuffer.allocate(0)).exceptionally(error -> null);
    }

    private void send(String type, Map<String, Object> data) {
        WebSocket webSocket = socket;
        if (webSocket == null) return;
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", type);
        frame.put("data", data);
        webSocket.sendText(GSON.toJson(frame), true)
                .exceptionally(error -> {
                    log.accept("上报失败: " + error.getMessage());
                    return null;
                });
    }

    private final class Handler implements WebSocket.Listener {
        @Override
        public void onOpen(WebSocket webSocket) {
            socket = webSocket;
            backoffMillis = 1_000L;
            log.accept("已连接后端: " + uri);
            send("hello", hello);
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            socket = null;
            log.accept("与后端断开(" + statusCode + "): " + reason);
            reconnect();
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            socket = null;
            log.accept("连接异常: " + error.getMessage());
            reconnect();
        }
    }
}
