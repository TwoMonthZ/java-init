package com.example.cloud.lab.netty.core;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.group.ChannelGroup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.Executor;

/**
 * 文本命令处理器 —— 本服务里"业务代码"的全部内容。
 *
 * <p><b>这个类是整个学习服务的核心</b>，因为它被两个服务器共用，
 * 差别只在于构造时传进来的 {@link #businessExecutor} 是 {@code null} 还是一个线程池：</p>
 *
 * <ul>
 *   <li><b>blocking 服务</b>（{@code businessExecutor == null}）：
 *       命令直接在 EventLoop 线程上执行。{@code SLOW 300} 就是在这条线程上
 *       {@code Thread.sleep(300)} —— 该 EventLoop 负责的<b>所有连接</b>在这 300ms 内
 *       完全停摆，连心跳都发不出去。</li>
 *   <li><b>offloaded 服务</b>（{@code businessExecutor != null}）：
 *       把命令包装成任务丢给业务线程池，EventLoop 线程立刻返回去处理下一个 IO 事件。
 *       {@code SLOW 300} 只占用一个业务线程。</li>
 * </ul>
 *
 * <p><b>为什么 {@code @Sharable}</b>：Netty 默认认为每个 ChannelHandler 实例只属于一个
 * Channel，重复加入 pipeline 会抛异常。加 {@code @Sharable} 表示"这个 handler 无状态、
 * 可以安全地被多个连接共用"。本类确实无状态（所有可变数据都在 {@link ServerStats}
 * 里用原子变量存），所以可以共用——省掉了每个连接 new 一个对象的开销。
 * 反过来说：<b>如果 handler 里有任何 per-connection 的字段，就绝不能加 @Sharable</b>，
 * 那会变成多个连接共享同一份状态，是最难查的一类 bug。</p>
 *
 * <p><b>关于响应乱序</b>：offloaded 模式下，两个命令的耗时不同，返回顺序可能与请求顺序不同。
 * 对本服务（教学用、命令互相独立）无害，但真实业务里如果需要按序响应，
 * 就必须在业务层自己做序号对齐，或者对同一连接串行化——这是"把业务搬到线程池"
 * 必须付的代价，不是免费的。</p>
 */
@ChannelHandler.Sharable
public class CommandHandler extends SimpleChannelInboundHandler<String> {

    private static final Logger log = LoggerFactory.getLogger(CommandHandler.class);

    private final String serverName;
    private final ServerStats stats;
    private final ChannelGroup channels;
    private final int maxSlowMillis;
    private final Executor businessExecutor;

    /**
     * @param serverName       服务器名字（blocking / offloaded），只用于日志
     * @param stats            计数器
     * @param channels         本服务的所有连接，BYE 与广播要用
     * @param maxSlowMillis    SLOW 命令的上限，防止页面把线程占死
     * @param businessExecutor 为 {@code null} 表示业务直接在 EventLoop 上跑
     */
    public CommandHandler(String serverName, ServerStats stats, ChannelGroup channels,
                          int maxSlowMillis, Executor businessExecutor) {
        this.serverName = serverName;
        this.stats = stats;
        this.channels = channels;
        this.maxSlowMillis = maxSlowMillis;
        this.businessExecutor = businessExecutor;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        stats.onConnected();
        // 必须手动把 channel 加入 ChannelGroup，否则 channels.size() 永远是 0、
        // writeAndFlush 广播给 0 个连接 —— 而 stats 里的连接数是另算的，
        // 于是会出现"state 里 connections=1、broadcast 却 sent=0"这种自相矛盾的现象。
        // ChannelGroup 自己会在 channel 关闭时移除它，不需要手工 remove。
        channels.add(ctx.channel());
        log.info("[{}] 连接建立：{}，当前连接数={}", serverName, ctx.channel().remoteAddress(),
                Integer.valueOf(stats.getConnections()));
        // 新连接先问个好，让客户端立刻确认"服务端真的收到我的连接了"
        ctx.writeAndFlush("WELCOME " + serverName + "\r\n");
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        stats.onDisconnected();
        log.info("[{}] 连接断开：{}，当前连接数={}", serverName, ctx.channel().remoteAddress(),
                Integer.valueOf(stats.getConnections()));
        super.channelInactive(ctx);
    }

    /**
     * 收到一行完整命令（帧已由管线里的解码器切好）。
     *
     * <p>注意 {@link SimpleChannelInboundHandler} 会在本方法返回后自动
     * {@code ReferenceCountUtil.release(msg)}。本类的 msg 是 {@code String}
     * （由 StringDecoder 转换而来），没有引用计数，所以自动释放是无害的空操作。
     * 但如果这里处理的是 {@code ByteBuf}，就<b>绝对不能</b>自己再 release 一次，
     * 那会 double-release。</p>
     */
    @Override
    protected void channelRead0(ChannelHandlerContext ctx, String line) {
        final String command = stripBom(line).trim();
        if (command.isEmpty()) {
            return;
        }
        stats.onCommand(command.length(), 0);

        if (businessExecutor == null) {
            // ---- blocking 模式：直接在当前 EventLoop 线程上执行 ----
            // 这里的 stack trace 里能看到 io.netty.channel.nio.NioEventLoop.run
            execute(ctx, command);
        } else {
            // ---- offloaded 模式：丢给业务线程池 ----
            // EventLoop 提交完任务立刻返回，继续 select 下一个 IO 事件。
            // 注意 writeAndFlush 本身是线程安全的，从业务线程调用也没问题
            // （Netty 内部会把写操作封装成任务 re-submit 回 EventLoop）。
            businessExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        execute(ctx, command);
                    } catch (RuntimeException e) {
                        log.warn("[{}] 业务线程执行命令失败：command={}, 原因={}", serverName, command, e.toString());
                    }
                }
            });
        }
    }

    /**
     * 真正处理一条命令。
     *
     * <p>所有分支都返回单行文本（不含换行），由调用方统一补 {@code \r\n}。
     * 之所以统一从 {@link #write} 出去，是想让"写响应"这件事只有一处实现，
     * 方便统计出站字节数。</p>
     */
    private void execute(ChannelHandlerContext ctx, String command) {
        String upper = command.toUpperCase();
        String reply;

        if ("PING".equals(upper)) {
            reply = "PONG";
        } else if (upper.startsWith("ECHO")) {
            // ECHO 后面的内容原样返回；这里演示"最小业务处理"
            String payload = command.length() > 4 ? command.substring(4).trim() : "";
            reply = "ECHO:" + payload;
        } else if ("TIME".equals(upper)) {
            reply = "TIME:" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date());
        } else if (upper.startsWith("SLOW")) {
            reply = slow(command, upper);
        } else if ("WHO".equals(upper)) {
            reply = "WHO:" + stats.getConnections();
        } else if ("BYE".equals(upper)) {
            // 服务端主动关闭：先回应再关，客户端才能拿到这句而不是直接 EOF
            write(ctx, "BYE:closing");
            log.info("[{}] 客户端请求断开：{}", serverName, ctx.channel().remoteAddress());
            ctx.close();
            return;
        } else {
            reply = "ERR:unknown command [" + command + "]，支持 PING / ECHO <文本> / TIME / SLOW <毫秒> / WHO / BYE";
        }
        write(ctx, reply);
    }

    /**
     * 模拟"耗时业务"。
     *
     * <p>用 {@code Thread.sleep} 而不是忙等：sleep 会释放 CPU，但它<b>依然占用线程</b>。
     * 这一点是关键——很多人以为"sleep 不占 CPU 所以无所谓"，而在 Netty 里
     * 占着 EventLoop 线程睡觉，后果与占着 CPU 跑循环一样严重：
     * 这条线程上所有连接的读写都会被推迟。</p>
     */
    private String slow(String command, String upper) {
        int millis = 100;
        String[] parts = command.split("\\s+");
        if (parts.length > 1) {
            try {
                millis = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException e) {
                return "ERR:SLOW 的参数必须是毫秒数，收到 [" + parts[1] + "]";
            }
        }
        if (millis < 0) {
            return "ERR:SLOW 的参数不能为负";
        }
        int capped = Math.min(millis, maxSlowMillis);
        try {
            Thread.sleep(capped);
        } catch (InterruptedException e) {
            // 恢复中断标记：吞掉 InterruptedException 不恢复标记，
            // 会让上层永远收不到"该停了"的信号。
            Thread.currentThread().interrupt();
            return "ERR:SLOW 被中断";
        }
        String note = capped < millis ? " (capped from " + millis + ")" : "";
        return "SLOW:DONE:" + capped + note;
    }

    /**
     * 去掉行首的 UTF-8 BOM（U+FEFF）。
     *
     * <p>这不是假想问题：用 .NET 的 {@code StreamWriter} 连上来写第一行时，
     * 它会自动在流开头写 EF BB BF，于是 {@code PING} 到达服务端时实际是
     * {@code \uFEFFPING}。{@link String#trim()} 只处理 &lt;= 0x20 的字符，
     * 不会去掉 U+FEFF，结果第一条命令必然被判成 unknown command ——
     * 而后面几条都正常，看起来像"随机失败"，极难排查。</p>
     *
     * <p>同理，用记事本另存的脚本文件、某些语言的默认文本流编码也会带 BOM。
     * 协议层加一道清洗比要求所有客户端都别写 BOM 要现实。</p>
     */
    private static String stripBom(String line) {
        if (line == null) {
            return "";
        }
        if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
            return line.substring(1);
        }
        return line;
    }

    private void write(ChannelHandlerContext ctx, String reply) {
        String line = reply + "\r\n";
        stats.onCommand(0, line.length());
        ctx.writeAndFlush(line);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        // 解码器抛的异常（例如行太长 TooLongFrameException）会走到这里。
        // 处理原则：记日志 + 关连接。不关的话这条连接会停在半包状态，
        // 后续数据永远解不出来，变成"僵尸连接"。
        log.warn("[{}] 连接异常，关闭：{}，原因={}", serverName, ctx.channel().remoteAddress(), cause.toString());
        ctx.close();
    }

    /** 供广播使用：拿到本服务的连接集合。 */
    public ChannelGroup getChannels() {
        return channels;
    }
}
