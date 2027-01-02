package xyz.apleax.agent;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 与后端保持一条 WebSocket 连接，断线自动重连
 *
 * @author Apleax
 */
public final class AgentClient {
    private static final Gson GSON = new Gson();
    private static final Type FRAME_TYPE = new TypeToken<Map<String, Object>>() {
    }.getType();
    private static final long MAX_BACKOFF_MILLIS = 60_000L;
    /**
     * 同一进程允许被后端重新分配 serverId 的次数上限
     */
    private static final int MAX_ASSIGNMENTS = 3;

    private final URI uri;
    private final Map<String, Object> hello;
    private final Consumer<String> log;
    private final Consumer<String> onAssigned;
    private final Consumer<SkinRefresh> onSkinRefresh;
    private final HttpClient httpClient;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean connecting = new AtomicBoolean();
    private final AtomicBoolean waitingReconnect = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicInteger assignedCount = new AtomicInteger();
    private volatile WebSocket socket;
    private volatile long backoffMillis = 1_000L;

    public AgentClient(String backend, Map<String, Object> hello, Consumer<String> log, Consumer<String> onAssigned,
                       Consumer<SkinRefresh> onSkinRefresh) {
        this.uri = URI.create(backend);
        this.hello = hello;
        this.log = log;
        this.onAssigned = onAssigned;
        this.onSkinRefresh = onSkinRefresh;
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
        if (stopped.get()) return;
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
        if (stopped.get()) return;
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

    /**
     * 解析后端帧：assign（重新分配 serverId）与 skin-refresh（皮肤刷新），其余类型忽略
     */
    void handleText(String text) {
        if (text.length() > SkinRefresh.MAX_FRAME_LENGTH) {
            log.accept("忽略超长后端帧");
            return;
        }
        Map<String, Object> frame;
        try {
            frame = GSON.fromJson(text, FRAME_TYPE);
        } catch (RuntimeException e) {
            // 只记录异常类型：解析失败的帧可能带有纹理值，异常消息不保证不含帧内容
            log.accept("无法解析后端帧: " + e.getClass().getSimpleName());
            return;
        }
        if (frame == null) return;
        Object type = frame.get("type");
        if (SkinRefresh.FRAME_TYPE.equals(type)) {
            SkinRefresh refresh = SkinRefresh.fromData(frame.get("data"));
            if (refresh != null) handleSkinRefresh(refresh);
            return;
        }
        if (!"assign".equals(String.valueOf(type))) return;
        if (!(frame.get("data") instanceof Map<?, ?> data)) return;
        Object serverId = data.get("serverId");
        if (serverId != null) handleAssign(String.valueOf(serverId));
    }

    /**
     * 交给平台切回自己的线程执行；回调异常只记类型，不回执也不影响后续 assign
     */
    private void handleSkinRefresh(SkinRefresh refresh) {
        try {
            onSkinRefresh.accept(refresh);
        } catch (RuntimeException e) {
            log.accept("处理皮肤刷新失败: " + e.getClass().getSimpleName());
        }
    }

    /**
     * 应用后端分配的 serverId：写回后断开重连；超过上限则停止重连
     */
    private void handleAssign(String serverId) {
        if (serverId.isBlank() || assignedCount.incrementAndGet() > MAX_ASSIGNMENTS) {
            stopped.set(true);
            log.accept("重分配次数已达上限(" + MAX_ASSIGNMENTS + ")，停止重连");
            closeQuietly();
            return;
        }
        log.accept("后端分配新 serverId: " + serverId + "，写入并重连");
        try {
            onAssigned.accept(serverId);
        } catch (RuntimeException e) {
            log.accept("应用新 serverId 失败: " + e.getMessage());
        }
        closeQuietly();
    }

    private void closeQuietly() {
        WebSocket current = socket;
        socket = null;
        if (current == null) return;
        try {
            current.sendClose(1000, "assign");
        } catch (RuntimeException e) {
            log.accept("关闭连接失败: " + e.getMessage());
        }
    }

    private final class Handler implements WebSocket.Listener {
        private final StringBuilder textBuffer = new StringBuilder();
        private boolean discardingOversized;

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
            if (discardingOversized) {
                if (last) discardingOversized = false;
            } else if (textBuffer.length() + data.length() > SkinRefresh.MAX_FRAME_LENGTH) {
                textBuffer.setLength(0);
                discardingOversized = !last;
                log.accept("忽略超长后端帧");
            } else {
                textBuffer.append(data);
                if (last) {
                    String text = textBuffer.toString();
                    textBuffer.setLength(0);
                    handleText(text);
                }
            }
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
