package com.example.cloud.lab.netty.core;

import com.example.cloud.lab.netty.config.NettyProperties;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.LineBasedFrameDecoder;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.CharsetUtil;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一个可启动、可停止的 Netty TCP 服务器。
 *
 * <p>本服务会创建两个实例，只有 {@code businessExecutor} 不同。类注释里所有"为什么"
 * 都围绕这一点展开，读这一个类就够理解 Netty 服务器的启动套路了。</p>
 *
 * <h3>启动一个 Netty 服务端的固定四步</h3>
 * <ol>
 *   <li>{@code EventLoopGroup}：boss 组负责 accept，worker 组负责已连接通道的读写。
 *       boss 通常 1 个线程就够（accept 很快），worker 取 CPU 核数。</li>
 *   <li>{@code ServerBootstrap}：配置组、通道类型、TCP 选项、子通道的 pipeline。</li>
 *   <li>{@code bind(port).sync()}：绑定端口，{@code sync()} 等绑定完成才继续往下走。
 *       不 sync 的话 {@code bind} 是异步的，紧接着的日志会打出"启动成功"但其实还没监听。</li>
 *   <li>关闭时 {@code shutdownGracefully()}，并释放端口。</li>
 * </ol>
 */
public class NettyServer {

    private static final Logger log = LoggerFactory.getLogger(NettyServer.class);

    private final String name;
    private final int port;
    private final NettyProperties props;
    private final boolean offloaded;

    private final ServerStats stats = new ServerStats();
    /** 本服务所有活跃连接。用 GlobalEventExecutor 做 executor 是因为它只是个通知器，不需要自己的线程。 */
    private final ChannelGroup channels = new DefaultChannelGroup("netty-" + System.nanoTime(), GlobalEventExecutor.INSTANCE);

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private ExecutorService businessPool;
    private Channel serverChannel;
    private CommandHandler commandHandler;

    /**
     * @param name      展示用名字（blocking / offloaded）
     * @param port      监听端口
     * @param props     配置
     * @param offloaded true = 业务提交到独立线程池；false = 业务直接跑在 EventLoop 上
     */
    public NettyServer(String name, int port, NettyProperties props, boolean offloaded) {
        this.name = name;
        this.port = port;
        this.props = props;
        this.offloaded = offloaded;
    }

    /** 启动并阻塞到端口真正监听成功。 */
    public void start() throws InterruptedException {
        // ---- 1. EventLoop 组 ----
        // boss 只要 1 个线程：accept 的连接建立事件非常轻，一个线程足够服务成千上万的连接。
        // worker 用配置值（默认 2，见 NettyProperties#workerThreads 的说明）。
        bossGroup = new NioEventLoopGroup(1, new NamedThreadFactory(name + "-boss"));
        workerGroup = new NioEventLoopGroup(props.getWorkerThreads(), new NamedThreadFactory(name + "-worker"));

        if (offloaded) {
            // ---- 业务线程池（只有 offloaded 服务需要）----
            // 用 Executors.newFixedThreadPool 而不是 Netty 的 DefaultEventExecutorGroup：
            // 后者是"另一组 EventLoop"，它的任务仍可能被 IO 事件插队；
            // 这里想要的是纯粹的、与 IO 完全无关的业务线程池，语义更直白。
            businessPool = Executors.newFixedThreadPool(props.getBusinessThreads(),
                    new NamedThreadFactory(name + "-biz"));
        }
        final Executor businessExecutor = offloaded ? businessPool : null;

        commandHandler = new CommandHandler(name, stats, channels, props.getMaxSlowMillis(), businessExecutor);

        // ---- 2. ServerBootstrap ----
        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                // SO_BACKLOG：三次握手完成但还没被 accept 的连接队列长度。
                // 太小会在高并发建连时丢连接（表现为客户端 connect 超时），
                // 这里给 128 足够演示。
                .option(ChannelOption.SO_BACKLOG, Integer.valueOf(128))
                // SO_REUSEADDR：端口处于 TIME_WAIT 时还能重新绑定，
                // 否则本服务重启会偶发 "Address already in use"。
                .option(ChannelOption.SO_REUSEADDR, Boolean.TRUE)
                .childOption(ChannelOption.SO_KEEPALIVE, Boolean.TRUE)
                // TCP_NODELAY：关闭 Nagle 算法。Nagle 会把小包攒在一起发，
                // 对"一条命令一个响应"的交互式协议会造成几十毫秒的莫名延迟。
                // 这是 Netty 在交互场景里的标配。
                .childOption(ChannelOption.TCP_NODELAY, Boolean.TRUE)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ChannelPipeline p = ch.pipeline();
                        // ---- 3. 管线：入站从上到下，出站从下到上 ----
                        // IdleStateHandler 放最前面：它只看"有没有数据进来"这件事，
                        // 不关心数据内容，所以要在解码之前就统计。
                        p.addLast("idle", new IdleStateHandler(props.getIdleSeconds(), 0, 0, TimeUnit.SECONDS));
                        // LineBasedFrameDecoder 解决 TCP 粘包/半包：按 \n 切帧。
                        // 参数 1 是单行最大字节数（超过抛 TooLongFrameException），
                        // 参数 2 是"是否把行尾的 \n \r\n 一起去掉"。
                        p.addLast("frame", new LineBasedFrameDecoder(props.getMaxFrameLength(), true, true));
                        // StringDecoder：ByteBuf → String。它会处理"一个 UTF-8 字符被切在
                        // 两个 TCP 包中间"的情况（内部用 CharsetDecoder 累积状态）。
                        p.addLast("decoder", new StringDecoder(CharsetUtil.UTF_8));
                        // StringEncoder：String → ByteBuf（出站，所以实际是在写响应时生效）
                        p.addLast("encoder", new StringEncoder(CharsetUtil.UTF_8));
                        // 业务处理器放最后：此时 msg 已经是干净的 String，
                        // 不用再关心粘包、编码这些底层细节。
                        p.addLast("handler", commandHandler);
                    }
                });

        // ---- 4. 绑定端口 ----
        // sync() 是必须的：不等待的话方法立刻返回，端口可能还没真正 listen。
        serverChannel = bootstrap.bind(new InetSocketAddress(port)).sync().channel();
        log.info("[{}] Netty TCP 服务已启动：port={}, boss=1 线程, worker={} 线程, 业务线程={}",
                name, Integer.valueOf(port), Integer.valueOf(props.getWorkerThreads()),
                offloaded ? String.valueOf(props.getBusinessThreads()) : "无（业务在 EventLoop 上执行）");
    }

    /** 停止：先关服务通道（停止接受新连接），再优雅关闭所有组。 */
    public void stop() {
        log.info("[{}] 正在停止 Netty TCP 服务…", name);
        try {
            if (serverChannel != null) {
                serverChannel.close().syncUninterruptibly();
            }
            // close() 会通知所有已连接客户端，比直接 shutdown 更友好
            channels.close().awaitUninterruptibly(2000);
        } catch (RuntimeException e) {
            log.warn("[{}] 关闭通道时出错（忽略）：{}", name, e.toString());
        } finally {
            if (businessPool != null) {
                businessPool.shutdownNow();
            }
            if (bossGroup != null) {
                bossGroup.shutdownGracefully();
            }
            if (workerGroup != null) {
                workerGroup.shutdownGracefully();
            }
        }
    }

    /**
     * 广播一行文本给本服务的所有连接。
     *
     * @return 实际收到的连接数
     */
    public int broadcast(String message) {
        String line = "[广播] " + message + "\r\n";
        channels.writeAndFlush(line);
        return channels.size();
    }

    public String getName() {
        return name;
    }

    public int getPort() {
        return port;
    }

    public ServerStats getStats() {
        return stats;
    }

    public boolean isRunning() {
        return serverChannel != null && serverChannel.isActive();
    }

    public boolean isOffloaded() {
        return offloaded;
    }

    /** 给线程起个有意义的名字，线程 dump 时能一眼看出是哪个服务的哪一组。 */
    private static class NamedThreadFactory implements ThreadFactory {
        private final String prefix;
        private final AtomicInteger seq = new AtomicInteger();

        NamedThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, prefix + "-" + seq.incrementAndGet());
            // 守护线程：JVM 退出时不阻塞。生产环境要谨慎——守护线程会在
            // 主线程结束时被直接杀掉，可能丢正在处理的任务。本服务是教学用，够。
            t.setDaemon(true);
            return t;
        }
    }
}
