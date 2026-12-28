package xyz.apleax.ALogin.WebSocket;

import org.junit.jupiter.api.Test;
import org.noear.solon.net.websocket.WebSocket;

import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UNV-06：/ws/agent 文本帧大小上限（{@link AgentEndpoint#onMessage} 应用层拦截，
 * 超限/空帧关闭连接；沿用历史应用层防御，不依赖具体 HTTP Server 的帧大小配置）。
 */
class AgentEndpointTest {

    /**
     * 最小 WebSocket 桩：只记录 close() 调用次数，其余方法返回类型默认值。
     */
    private static WebSocket stub(AtomicInteger closeCount) {
        return (WebSocket) Proxy.newProxyInstance(
                WebSocket.class.getClassLoader(),
                new Class<?>[]{WebSocket.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        closeCount.incrementAndGet();
                        return null;
                    }
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) return false;
                    if (type == int.class) return 0;
                    if (type == long.class) return 0L;
                    return null;
                });
    }

    @Test
    void oversizedTextFrameIsRejectedAndClosed() {
        AtomicInteger closes = new AtomicInteger();
        WebSocket socket = stub(closes);
        new AgentEndpoint().onMessage(socket, "a".repeat(AgentEndpoint.MAX_FRAME_CHARS + 1));
        assertEquals(1, closes.get(), "超过 65536 字符的帧必须关闭连接");
    }

    @Test
    void nullTextFrameIsRejectedAndClosed() {
        AtomicInteger closes = new AtomicInteger();
        WebSocket socket = stub(closes);
        new AgentEndpoint().onMessage(socket, (String) null);
        assertEquals(1, closes.get(), "空帧必须关闭连接");
    }

    @Test
    void maxBoundaryFramePassesSizeGuard() {
        // 恰好 65536 字符：通过大小守卫；内容不是合法 JSON 帧，解析失败后按原逻辑忽略，不关闭
        AtomicInteger closes = new AtomicInteger();
        WebSocket socket = stub(closes);
        new AgentEndpoint().onMessage(socket, "a".repeat(AgentEndpoint.MAX_FRAME_CHARS));
        assertEquals(0, closes.get(), "边界内帧不得被大小守卫关闭");
    }

    @Test
    void normalUnknownTypeFrameDoesNotClose() {
        AtomicInteger closes = new AtomicInteger();
        WebSocket socket = stub(closes);
        new AgentEndpoint().onMessage(socket, "{\"type\":\"bogus\",\"data\":{}}");
        assertEquals(0, closes.get(), "正常帧不得被误关闭");
    }

    @Test
    void binaryFrameIsRejectedAndClosed() {
        // agent 协议只有 JSON 文本帧；二进制帧（无论大小）整帧拒绝
        AtomicInteger closes = new AtomicInteger();
        WebSocket socket = stub(closes);
        new AgentEndpoint().onMessage(socket, ByteBuffer.wrap(new byte[]{1, 2, 3, 4}));
        assertEquals(1, closes.get(), "二进制帧不属于 agent 协议，必须关闭连接");
    }
}
