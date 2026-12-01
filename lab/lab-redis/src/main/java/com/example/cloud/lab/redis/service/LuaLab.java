package com.example.cloud.lab.redis.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lua 实验：为什么"读-判断-写"必须放进一段 Lua。
 *
 * <p>核心结论先说：<b>Redis 执行脚本是原子的</b>。服务端把整个脚本当作一条命令执行，
 * 期间不会插入别的客户端命令。所以"先 GET 判断，再 INCR"这种三步逻辑，
 * 拆成三条命令发出去就会有竞态；写成一段 Lua 就没有。</p>
 *
 * <p>本实验用同一份业务逻辑做两组对照：</p>
 * <ol>
 *   <li><b>非原子版</b>：GET → 判断 → INCR，三条命令。N 个线程并发抢 100 个库存，
 *       会出现超卖（最终计数 &gt; 100）。</li>
 *   <li><b>Lua 版</b>：同样的逻辑写成脚本，一次 {@code EVALSHA} 发过去，
 *       永远不超卖。</li>
 * </ol>
 *
 * <p><b>为什么用 {@code DefaultRedisScript} 而不是 {@code redisTemplate.execute(RedisCallback)}</b>：
 * RedisCallback 拿到的是连接，仍然是一条条发命令，不构成原子性；
 * 只有 {@code EVAL}/{@code EVALSHA} 才会让服务端把脚本当整体执行。</p>
 *
 * <p><b>关于 EVALSHA</b>：Spring Data Redis 的 {@link DefaultRedisScript} 会自动先尝试
 * {@code EVALSHA}，遇到 {@code NOSCRIPT} 再回退到 {@code EVAL} 并把脚本缓存到本地，
 * 所以第一次调用稍慢之后就走 40 字节的 sha1 了。这也是为什么脚本要"尽量短"——
 * 它每次都要经过网络传到 Redis 解析，脚本越长单次开销越大。</p>
 */
@Service
public class LuaLab {

    private static final Logger log = LoggerFactory.getLogger(LuaLab.class);

    private static final String STOCK_KEY = "lab:lua:stock";
    private static final String SOLD_KEY = "lab:lua:sold";

    /**
     * 非原子的"判断再扣减"：三条独立命令。
     *
     * <p>注意这里连 {@code DECR} 都没用——用的是 GET + 判断 + DECR，
     * 竞态窗口就在 GET 与 DECR 之间。哪怕只写成一条 {@code DECR} 也不能防超卖：
     * {@code DECR} 在库存为 0 时会把值变成 -1，超卖照样发生。
     * 真正需要的是"条件更新"，这在 Redis 里只能靠 Lua 或 WATCH/MULTI。</p>
     */
    public int nonAtomicDeduct(int attempts, int initialStock) {
        redis.opsForValue().set(STOCK_KEY, String.valueOf(initialStock));
        redis.opsForValue().set(SOLD_KEY, "0");
        int oversold = 0;
        for (int i = 0; i < attempts; i++) {
            String v = redis.opsForValue().get(STOCK_KEY);
            int stock = v == null ? 0 : Integer.parseInt(v);
            if (stock > 0) {
                // 竞态点：读到 stock>0 之后、DECR 之前，别的线程可能已经把它扣光了
                Long left = redis.opsForValue().decrement(STOCK_KEY);
                if (left != null && left >= 0) {
                    redis.opsForValue().increment(SOLD_KEY);
                } else {
                    oversold++;
                }
            }
        }
        String left = redis.opsForValue().get(STOCK_KEY);
        return left == null ? 0 : Integer.parseInt(left);
    }

    /** 扣减库存的 Lua：KEYS[1]=库存，KEYS[2]=已售；ARGV[1]=每次扣的数量。 */
    private static final String DEDUCT_LUA =
            "local stock = tonumber(redis.call('GET', KEYS[1]) or '0')\n"
                    + "local want  = tonumber(ARGV[1])\n"
                    + "if stock < want then\n"
                    + "  return -1\n"                       // 库存不足，明确返回 -1
                    + "end\n"
                    + "redis.call('DECRBY', KEYS[1], want)\n"
                    + "redis.call('INCRBY', KEYS[2], want)\n"
                    + "return stock - want\n";              // 返回剩余

    private final RedisScript<Long> deductScript =
            new DefaultRedisScript<Long>(DEDUCT_LUA, Long.class);

    /**
     * Lua 版扣减：并发跑 attempts 次，看会不会超卖。
     *
     * <p>返回里会带上"成功次数 / 库存不足次数 / 最终剩余"，用来和
     * {@link #nonAtomicDeduct} 对照。只要 Lua 版最终剩余 &gt;= 0 且
     * 成功次数 == initialStock，就说明原子性生效。</p>
     */
    public Map<String, Object> luaDeduct(int attempts, int initialStock, int concurrency) throws InterruptedException {
        redis.opsForValue().set(STOCK_KEY, String.valueOf(initialStock));
        redis.opsForValue().set(SOLD_KEY, "0");

        final AtomicInteger success = new AtomicInteger();
        final AtomicInteger rejected = new AtomicInteger();
        final List<String> errors = java.util.Collections.synchronizedList(new ArrayList<String>());
        final CountDownLatch gate = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(concurrency);

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        long start = System.currentTimeMillis();
        try {
            for (int t = 0; t < concurrency; t++) {
                final int perThread = attempts / concurrency + (t < attempts % concurrency ? 1 : 0);
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            gate.await();
                            for (int i = 0; i < perThread; i++) {
                                Long r = redis.execute(deductScript,
                                        java.util.Arrays.asList(STOCK_KEY, SOLD_KEY), "1");
                                if (r != null && r.longValue() >= 0) {
                                    success.incrementAndGet();
                                } else {
                                    rejected.incrementAndGet();
                                }
                            }
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        } catch (RuntimeException e) {
                            errors.add(e.toString());
                        } finally {
                            done.countDown();
                        }
                    }
                });
            }
            gate.countDown();
            done.await(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        long cost = System.currentTimeMillis() - start;

        String leftRaw = redis.opsForValue().get(STOCK_KEY);
        int left = leftRaw == null ? -999 : Integer.parseInt(leftRaw);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("mode", "lua");
        out.put("initialStock", Integer.valueOf(initialStock));
        out.put("attempts", Integer.valueOf(attempts));
        out.put("concurrency", Integer.valueOf(concurrency));
        out.put("sold", Integer.valueOf(success.get()));
        out.put("rejected", Integer.valueOf(rejected.get()));
        out.put("stockLeft", Integer.valueOf(left));
        out.put("oversold", Boolean.valueOf(left < 0 || success.get() > initialStock));
        out.put("costMs", Long.valueOf(cost));
        out.put("errors", errors);
        out.put("scriptSha", sha());
        out.put("why", "整段脚本在 Redis 单线程里一次执行完，GET 判断与 DECRBY 之间不可能插入"
                + "别的客户端命令，所以条件更新是原子的。");
        cleanup();
        return out;
    }

    /**
     * 非原子版的并发对照。
     */
    public Map<String, Object> nonAtomicRun(int attempts, int initialStock, int concurrency) throws InterruptedException {
        redis.opsForValue().set(STOCK_KEY, String.valueOf(initialStock));
        redis.opsForValue().set(SOLD_KEY, "0");

        final AtomicInteger success = new AtomicInteger();
        final CountDownLatch gate = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(concurrency);
        final List<String> errors = java.util.Collections.synchronizedList(new ArrayList<String>());

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        long start = System.currentTimeMillis();
        try {
            for (int t = 0; t < concurrency; t++) {
                final int perThread = attempts / concurrency + (t < attempts % concurrency ? 1 : 0);
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            gate.await();
                            for (int i = 0; i < perThread; i++) {
                                String v = redis.opsForValue().get(STOCK_KEY);
                                int stock = v == null ? 0 : Integer.parseInt(v);
                                if (stock > 0) {
                                    // 故意留出竞态窗口：读与写是两次网络往返
                                    redis.opsForValue().decrement(STOCK_KEY);
                                    redis.opsForValue().increment(SOLD_KEY);
                                    success.incrementAndGet();
                                }
                            }
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        } catch (RuntimeException e) {
                            errors.add(e.toString());
                        } finally {
                            done.countDown();
                        }
                    }
                });
            }
            gate.countDown();
            done.await(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        long cost = System.currentTimeMillis() - start;

        String leftRaw = redis.opsForValue().get(STOCK_KEY);
        int left = leftRaw == null ? -999 : Integer.parseInt(leftRaw);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("mode", "nonAtomic");
        out.put("initialStock", Integer.valueOf(initialStock));
        out.put("attempts", Integer.valueOf(attempts));
        out.put("concurrency", Integer.valueOf(concurrency));
        out.put("sold", Integer.valueOf(success.get()));
        out.put("stockLeft", Integer.valueOf(left));
        out.put("oversold", Boolean.valueOf(left < 0 || success.get() > initialStock));
        out.put("costMs", Long.valueOf(cost));
        out.put("errors", errors);
        out.put("why", "GET → 判断 → DECR 是三次独立往返，读到 stock>0 之后、DECR 之前，"
                + "别的线程可能已经把库存扣光，于是卖出数量超过初始库存、库存变成负数。"
                + "并发越高、命中窗口的概率越大。");
        cleanup();
        return out;
    }

    /**
     * 一次跑完两组对照，直接给结论。
     */
    public Map<String, Object> compare(int initialStock, int concurrency, int rounds) throws InterruptedException {
        int attempts = initialStock + Math.max(1, initialStock / 2); // 故意多抢一半
        Map<String, Object> nonAtomic = nonAtomicRun(attempts, initialStock, concurrency);
        Map<String, Object> lua = luaDeduct(attempts, initialStock, concurrency);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("initialStock", Integer.valueOf(initialStock));
        out.put("attempts", Integer.valueOf(attempts));
        out.put("concurrency", Integer.valueOf(concurrency));
        out.put("rounds", Integer.valueOf(rounds));
        out.put("nonAtomic", nonAtomic);
        out.put("lua", lua);
        boolean nonAtomicBad = Boolean.TRUE.equals(nonAtomic.get("oversold"));
        boolean luaOk = !Boolean.TRUE.equals(lua.get("oversold"));
        out.put("conclusion", (nonAtomicBad
                ? "非原子版超卖了（库存剩 " + nonAtomic.get("stockLeft") + "，卖出 " + nonAtomic.get("sold") + "）"
                : "本轮非原子版侥幸没超卖（并发不够高或窗口没撞上），多跑几次就会看到")
                + "；Lua 版"
                + (luaOk ? "始终正确（库存剩 " + lua.get("stockLeft") + "，卖出 " + lua.get("sold") + "）" : "竟然也超卖了，请检查脚本"));
        out.put("hint", "并发调到 8 以上、库存设小一点（比如 100），非原子版的错误就稳定复现。");
        return out;
    }

    /** 脚本的 SHA1，页面上展示"为什么第二次起只传 40 字节"。 */
    public String sha() {
        return org.springframework.util.DigestUtils.md5DigestAsHex(DEDUCT_LUA.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 脚本源码，页面直接展示。 */
    public String scriptSource() {
        return DEDUCT_LUA;
    }

    public int cleanup() {
        Long n = redis.delete(java.util.Arrays.asList(STOCK_KEY, SOLD_KEY));
        return n == null ? 0 : n.intValue();
    }

    private final StringRedisTemplate redis;

    public LuaLab(StringRedisTemplate redis) {
        this.redis = redis;
    }
}
