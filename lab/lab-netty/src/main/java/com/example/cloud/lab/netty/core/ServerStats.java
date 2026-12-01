package com.example.cloud.lab.netty.core;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一个 Netty TCP 服务器的运行计数器。
 *
 * <p>全部用 {@code Atomic*} 而不是 {@code synchronized}：这些计数在每个连接建立、
 * 每条命令到达时都会更新，属于典型的"写多读少、且不需要与其他状态保持一致"的场景。
 * 用 CAS 的代价远低于锁——这点在 Netty 里是普遍原则，EventLoop 线程上尤其不能随便加锁。</p>
 *
 * <p>注意 {@link #connections} 是<b>当前</b>连接数（会减），{@link #peakConnections}
 * 是历史峰值（只增不减）。峰值的意义在于：现在只有 1 个连接，不代表刚才没有 20 个
 * 连接把线程占满过——排查"为什么会卡"时，峰值比当前值有用。</p>
 */
public class ServerStats {

    /** 当前活跃连接数。 */
    private final AtomicInteger connections = new AtomicInteger();

    /** 历史峰值连接数。 */
    private final AtomicInteger peakConnections = new AtomicInteger();

    /** 累计处理的命令条数。 */
    private final AtomicLong commands = new AtomicLong();

    /** 累计收到的字节数（解码后的字符串长度，不是 TCP 字节，够用且便宜）。 */
    private final AtomicLong bytesIn = new AtomicLong();

    /** 累计发出的字节数。 */
    private final AtomicLong bytesOut = new AtomicLong();

    public void onConnected() {
        int now = connections.incrementAndGet();
        // 用 CAS 更新峰值：并发连接时可能多个线程同时进这里，peakConnections
        // 不能被"较小的 now"覆盖回去。
        int peak;
        do {
            peak = peakConnections.get();
            if (now <= peak) {
                return;
            }
        } while (!peakConnections.compareAndSet(peak, now));
    }

    public void onDisconnected() {
        connections.decrementAndGet();
    }

    public void onCommand(int inBytes, int outBytes) {
        commands.incrementAndGet();
        bytesIn.addAndGet(inBytes);
        bytesOut.addAndGet(outBytes);
    }

    public int getConnections() {
        return connections.get();
    }

    public int getPeakConnections() {
        return peakConnections.get();
    }

    public long getCommands() {
        return commands.get();
    }

    public long getBytesIn() {
        return bytesIn.get();
    }

    public long getBytesOut() {
        return bytesOut.get();
    }
}
