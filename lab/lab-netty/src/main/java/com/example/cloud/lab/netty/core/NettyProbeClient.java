package com.example.cloud.lab.netty.core;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LineBasedFrameDecoder;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.util.CharsetUtil;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 一个最短的 Netty 客户端：连上去、发一行命令、等一行响应、关掉。
 *
 * <p>教学接口 {@code /netty/probe} 与 {@code /netty/lab/*} 都靠它去"真的走一遍 TCP"，
 * 而不是直接调用 handler 的方法。这样页面测出来的数字是真实网络往返 + 真实排队，
 * 才说明问题。</p>
 *
 * <p><b>为什么客户端也写完整的 Netty 而不是用 Socket</b>：一是让读者看到客户端侧
 * 的 Bootstrap 写法（比服务端简单很多：只要一个 EventLoopGroup，没有 boss/worker 之分）；
 * 二是服务端用的是 {@code \r\n} 分帧，用 Netty 的 {@link LineBasedFrameDecoder}
 * 天然对齐，不用自己处理半包。</p>
 *
 * <p><b>每次请求新建连接，不复用</b>：这是刻意选择。复用连接就要处理"响应如何与请求配对"
 * （需要请求序号或 Promise 队列），会把示例复杂化；而本服务的所有实验都是"一次性探测"，
 * 新建连接的那点开销（本机 < 1ms）相对 SLOW 命令可以忽略。
 * 唯一需要注意的是：不复用就测不到"连接建立耗时"，所以这里把耗时分成
 * {@code connectMs} 与 {@code responseMs} 两段返回。</p>
 */
public class NettyProbeClient {

    /** 一次探测的结果。 */
    public static class ProbeResult {
        public final String response;
        public final long connectMs;
        public final long responseMs;

        ProbeResult(String response, long connectMs, long responseMs) {
            this.response = response;
            this.connectMs = connectMs;
            this.responseMs = responseMs;
        }

        public long getTotalMs() {
            return connectMs + responseMs;
        }
    }

    /**
     * 发一行命令并等第一行响应。
     *
     * @param port      目标端口
     * @param command   命令（不要带换行，方法内部会补 \r\n）
     * @param timeoutMs 整体超时（连接 + 等待响应）
     * @throws RuntimeException 连接失败或超时
     */
    public static ProbeResult send(int port, String command, int timeoutMs) {
        EventLoopGroup group = new NioEventLoopGroup(1);
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] holder = new String[1];
        final long[] connectDone = new long[1];
        final long[] sent = new long[1];
        final long start = System.nanoTime();

        try {
            Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(group)
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Integer.valueOf(Math.min(timeoutMs, 3000)))
                    .option(ChannelOption.TCP_NODELAY, Boolean.TRUE)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new LineBasedFrameDecoder(8192, true, true));
                            ch.pipeline().addLast(new StringDecoder(CharsetUtil.UTF_8));
                            ch.pipeline().addLast(new StringEncoder(CharsetUtil.UTF_8));
                            ch.pipeline().addLast(new SimpleChannelInboundHandler<String>() {
                                @Override
                                protected void channelRead0(ChannelHandlerContext ctx, String line) {
                                    // 服务端在连接建立时会先发一行 WELCOME，命令的响应是它之后的下一行。
                                    // 这里只取第一条"非 WELCOME"的行作为本次命令的响应。
                                    if (line != null && line.startsWith("WELCOME") && holder[0] == null) {
                                        return;
                                    }
                                    if (holder[0] == null) {
                                        holder[0] = line;
                                        latch.countDown();
                                    }
                                }

                                @Override
                                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                    ctx.close();
                                    latch.countDown();
                                }
                            });
                        }
                    });

            ChannelFuture connectFuture = bootstrap.connect("127.0.0.1", port).sync();
            connectDone[0] = System.nanoTime();
            Channel channel = connectFuture.channel();

            sent[0] = System.nanoTime();
            channel.writeAndFlush(command + "\r\n");

            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            long end = System.nanoTime();

            if (!ok || holder[0] == null) {
                throw new RuntimeException("等待响应超时（" + timeoutMs + "ms）：port=" + port + ", command=" + command);
            }

            long connectMs = Math.max(0, (connectDone[0] - start) / 1_000_000L);
            long responseMs = Math.max(0, (end - sent[0]) / 1_000_000L);
            return new ProbeResult(holder[0], connectMs, responseMs);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("探测失败：port=" + port + ", 原因=" + e.toString(), e);
        } finally {
            // shutdownGracefully 是异步的，但这里不等它——本方法可能在 HTTP 线程上被高频调用，
            // 等关闭会拖慢接口。Netty 的组会自己把线程收掉。
            group.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS);
        }
    }
}
