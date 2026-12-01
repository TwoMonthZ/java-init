package com.example.cloud.lab.netty.service;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ByteBuf 实验室：把"读写指针"和"引用计数"这两件事，做成可以一步步看的动画数据。
 *
 * <p>ByteBuf 是 Netty 最基础也最容易被误解的类。两个核心机制：</p>
 *
 * <h3>一、双指针，读不删除</h3>
 * <pre>
 *   +-------------------+------------------+------------------+
 *   | 已读（可复用）    |  可读 readable   |   可写 writable  |
 *   +-------------------+------------------+------------------+
 *   0             readIndex          writeIndex        capacity
 * </pre>
 * <p>{@code readByte()} 只是把 readIndex 往前挪，底层数组一个字节都没动。
 * 所以 {@code readableBytes() == writeIndex - readIndex}，而不是"剩余容量"。
 * 想真正复用得调 {@code discardReadBytes()}（把可读部分挪到开头）或 {@code clear()}（双指针归零）。</p>
 *
 * <h3>二、引用计数，谁 retain 谁 release</h3>
 * <p>ByteBuf 用 {@code refCnt} 管理生命周期。分配出来是 1；{@code retain()} 加 1；
 * {@code release()} 减 1；减到 0 时内存归还给池（Pooled）或被 GC（Unpooled）。
 * <b>归 0 之后任何访问都是 use-after-free</b>，Netty 会在检测到这种访问时
 * 抛出 {@code IllegalReferenceCountException} —— 这是它比 C 语言友好的地方。</p>
 *
 * <p>最常见的泄漏场景是：handler 里把 msg 存到某个队列里异步处理，却忘了 retain，
 * 于是方法返回后 {@code SimpleChannelInboundHandler} 自动 release 掉了，
 * 异步线程拿到的是已释放的 ByteBuf。</p>
 *
 * <p>本类返回的是<b>每一步的静态快照</b>，不涉及真实并发，目的是让页面能"逐步播放"。
 * 每一步都真的对一个真 ByteBuf 做了操作，数字不是编的。</p>
 */
@Service
public class ByteBufLabService {

    private static final Logger log = LoggerFactory.getLogger(ByteBufLabService.class);

    /** 跑一次完整的 7 步演示。 */
    public Map<String, Object> run() {
        List<Map<String, Object>> steps = new ArrayList<Map<String, Object>>();
        int stepNo = 0;

        // ---- 1. 分配 ----
        // Unpooled 表示"不走内存池"，每次 new 一块新内存。
        // 生产环境应该用 PooledByteBufAllocator（Netty 默认），
        // 因为高频分配/释放时池化能省掉大量 GC 压力。
        // 这里用 Unpooled 只是为了让演示不依赖分配器的内部状态。
        ByteBuf buffer = Unpooled.buffer(8);
        steps.add(snapshot(++stepNo, "ByteBuf buffer = Unpooled.buffer(8)", buffer,
                "分配 8 字节堆缓冲，读写指针都在 0，还没有任何数据"));

        // ---- 2. 写 ----
        byte[] hello = "hello".getBytes(java.nio.charset.Charset.forName("UTF-8"));
        buffer.writeBytes(hello);
        steps.add(snapshot(++stepNo, "buffer.writeBytes(\"hello\".getBytes())", buffer,
                "写 5 字节：writeIndex 前进到 5，readIndex 不动，现在有 5 字节可读"));
        String written = ByteBufUtil.hexDump(buffer, buffer.readerIndex(), buffer.readableBytes());
        log.debug("[BYTEBUF] 写入后的十六进制={}", written);

        // ---- 3. 读一个字节 ----
        int b0 = buffer.readByte();
        steps.add(snapshot(++stepNo, "buffer.readByte()  // 返回 " + b0, buffer,
                "读 1 字节：readIndex 前进到 1，data 没有消失，只是可以被覆盖了"));

        // ---- 4. slice 零拷贝 ----
        // slice(index, length) 返回一个"视图"，与父 buffer 共享同一块内存，
        // 但有自己的读写指针。改视图里的数据，父 buffer 也会变——这是零拷贝的代价。
        ByteBuf slice = buffer.slice(1, 3);
        Map<String, Object> s4 = snapshot(++stepNo, "buffer.slice(1, 3)", buffer,
                "slice 是零拷贝视图：共享同一块底层数组，但有独立的读写指针。"
                        + "本视图可读 " + slice.readableBytes() + " 字节");
        s4.put("sliceReadable", Integer.valueOf(slice.readableBytes()));
        steps.add(s4);

        // ---- 5. retain ----
        buffer.retain();
        steps.add(snapshot(++stepNo, "buffer.retain()", buffer,
                "引用计数 +1 = 2。用途：把 ByteBuf 交给另一个线程/存进队列前先 retain，"
                        + "声明\"我也持有它\"，避免对方用完 release 后我这边变悬空"));

        // ---- 6. release 一次 ----
        buffer.release();
        steps.add(snapshot(++stepNo, "buffer.release()", buffer,
                "引用计数 -1 = 1。还没释放！只要有别人 retain 过，就必须等所有持有者都 release"));

        // ---- 7. release 到 0 ----
        // 先记下归零后的状态：readIndex/writeIndex 都归 0，refCnt=0。
        // 注意：此后不能再调 readableBytes() 之外的方法去读写内容，否则抛
        // IllegalReferenceCountException。
        boolean released = buffer.release();
        Map<String, Object> s7 = snapshot(++stepNo, "buffer.release()", buffer,
                "引用计数 -1 = 0，本次 release 真正回收内存（released=" + released + "）。"
                        + "此后任何读写都会抛 IllegalReferenceCountException —— 这是 Netty 在帮你抓 use-after-free");
        steps.add(s7);

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("steps", steps);
        m.put("summary", "ByteBuf 靠 readIndex/writeIndex 两个指针工作：读不是删除，只是移动指针；"
                + "slice/duplicate 是零拷贝视图，共享底层内存；refCnt 归 0 即释放，"
                + "谁 retain 谁负责 release 一次。忘了 release 就是内存泄漏，"
                + "release 两次就是 use-after-free。");
        m.put("allocator", "Unpooled（本演示）；生产用 PooledByteBufAllocator（Netty 默认）");
        m.put("demoBytes", written);
        return m;
    }

    /**
     * 拍一张当前状态的快照。
     *
     * <p>注意在 refCnt 为 0 时，只能读 {@code readIndex()}/{@code writeIndex()}/{@code refCnt()}
     * 这类元信息方法，<b>不能</b>调 {@code readableBytes()} 吗？——可以的，
     * {@code readableBytes()} 只是算术 {@code writeIndex - readIndex}，不碰内容。
     * 真正危险的是 {@code getByte()}、{@code readByte()}、{@code toString()} 这些读内容的操作。</p>
     */
    private Map<String, Object> snapshot(int step, String op, ByteBuf buffer, String note) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("step", Integer.valueOf(step));
        m.put("op", op);
        m.put("readIndex", Integer.valueOf(buffer.readerIndex()));
        m.put("writeIndex", Integer.valueOf(buffer.writerIndex()));
        m.put("capacity", Integer.valueOf(buffer.capacity()));
        // readableBytes 是纯算术，refCnt=0 时调用也安全
        m.put("readableBytes", Integer.valueOf(buffer.readableBytes()));
        m.put("refCnt", Integer.valueOf(buffer.refCnt()));
        m.put("note", note);
        return m;
    }
}
