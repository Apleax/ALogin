/*******************************************************************************
 * Copyright (c) 2017-2020, org.smartboot. All rights reserved.
 * project name: smart-http
 * file name: PostInputStream.java
 * Date: 2020-01-01
 * Author: sandao (zhengjunweimail@163.com)
 ******************************************************************************/

package org.smartboot.http.common.io;

import org.smartboot.http.common.enums.HttpStatus;
import org.smartboot.http.common.exception.HttpException;
import io.github.smartboot.socket.transport.AioSession;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * 请求体（Content-Length）输入流。
 * <p>
 * <b>ALogin 本地补丁（版本 2.5.22-alogin.1，见 libs/smart-http-common-patch/README.md）</b>
 * <p>
 * 上游 2.5.22（Maven Central 最新版，无官方修复）的 {@code read(byte[], int, int)} 在
 * {@code remaining > 0} 且读缓冲为空时调用 {@code session.read()} 并<b>忽略返回值</b>；
 * 客户端在发满 Content-Length 之前半关/断开时 {@code session.read()} 返回 {@code -1}（或 0），
 * 读缓冲仍为空 → {@code readLength == 0}、{@code remaining} 不变，随后以相同参数
 * 递归调用 {@code read(data, off + 0, len - 0)} → 无进展无限递归 → {@code StackOverflowError}
 * （R-07/B1-1）。同时，上游的尾递归会让调用栈随分片数增长。
 * <p>
 * 本补丁只做两处最小改动：
 * <ol>
 *     <li>阻塞读（{@code readListener == null}）时检查 {@code session.read()} 的返回值/缓冲：
 *     无进展（EOF/半关）立即抛 {@link IOException}（“请求体不完整”），不再以相同参数递归。
 *     Solon 的 {@code SmHttpContext.body} 会把读取异常映射为 400 Bad Request。</li>
 *     <li>把阻塞模式的尾递归改为等价的循环累计，消除随分片数增长的调用栈。</li>
 * </ol>
 * 正常请求（含 20MB 等上限判断）、非阻塞（{@code readListener != null}）路径的语义保持不变。
 *
 * @author 三刀
 * @version V1.0 , 2019/12/1
 */
public class PostInputStream extends BodyInputStream {
    private final long maxPayload;
    private long remaining;

    public PostInputStream(AioSession session, long contentLength, long maxPayload) {
        super(session);
        this.remaining = contentLength;
        this.maxPayload = maxPayload;
    }

    @Override
    public int read(byte[] data, int off, int len) throws IOException {
        if (maxPayload > 0L && remaining > maxPayload) {
            throw new HttpException(HttpStatus.PAYLOAD_TOO_LARGE);
        }

        checkState();
        if (data == null) {
            throw new NullPointerException();
        }
        if (isFinished()) {
            return -1;
        }
        if (len == 0) {
            return 0;
        }

        ByteBuffer byteBuffer = session.readBuffer();

        if (readListener != null) {
            if (anyAreClear(state, FLAG_READY | FLAG_IS_READY_CALLED)) {
                throw new IllegalStateException();
            }
            clearFlags(FLAG_IS_READY_CALLED);
        }

        // [ALogin patch] 上游此处是阻塞读 + 无界尾递归；改为循环累计，并在无进展时抛 IOException。
        int total = 0;
        while (remaining > 0 && total < len) {
            if (!byteBuffer.hasRemaining()) {
                if (readListener != null) {
                    // 非阻塞模式：没有可用数据就返回已读字节数，由 listener 事件驱动后续读取
                    clearFlags(FLAG_READY);
                    break;
                }
                // [ALogin patch] 原实现忽略 session.read() 返回值并递归重试；对端已半关/断开时
                // AioSession.read() 返回 -1（或 0）且读缓冲仍为空，递归不终止 → StackOverflowError。
                int read = session.read();
                byteBuffer = session.readBuffer();
                if (read <= 0 || !byteBuffer.hasRemaining()) {
                    throw new IOException("incomplete request body: " + remaining + " byte(s) missing");
                }
            }

            int readLength = Math.min(len - total, byteBuffer.remaining());
            if (remaining < readLength) {
                readLength = (int) remaining;
            }
            if (readLength <= 0) {
                // [ALogin patch] 防御性兜底：无进展绝不递归自调用（剩余>0、缓冲有数据且 len-total>0 时不可达）
                throw new IOException("incomplete request body: no progress, " + remaining + " byte(s) missing");
            }
            byteBuffer.get(data, off + total, readLength);
            remaining = remaining - readLength;
            total += readLength;

            if (readListener != null) {
                // 非阻塞模式与上游一致：只读取当前缓冲，不在此方法内等待后续数据
                if (remaining > 0 && !byteBuffer.hasRemaining()) {
                    clearFlags(FLAG_READY);
                }
                break;
            }
        }

        if (remaining <= 0) {
            setFlags(FLAG_FINISHED);
        }
        return total;
    }

    public void setReadListener(ReadListener listener) {
        if (listener == null) {
            throw new NullPointerException();
        }
        if (this.readListener != null) {
            throw new IllegalStateException();
        }
        this.readListener = new ReadListener() {
            @Override
            public void onDataAvailable() throws IOException {
                setFlags(FLAG_READY);
                listener.onDataAvailable();
                clearFlags(FLAG_READY);
                if (remaining == 0) {
                    listener.onAllDataRead();
                }
            }

            @Override
            public void onAllDataRead() throws IOException {
                listener.onAllDataRead();
            }

            @Override
            public void onError(Throwable t) {
                listener.onError(t);
            }
        };
    }
}
