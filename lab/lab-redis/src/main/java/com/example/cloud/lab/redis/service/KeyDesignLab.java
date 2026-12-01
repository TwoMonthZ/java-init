package com.example.cloud.lab.redis.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Redis key 设计的正反例对照。
 *
 * <p>JD 第 5 条点名"Redis Cluster 下的 key 设计"。Cluster 的核心约束是
 * <b>所有多 key 操作必须落在同一个 slot</b>，而 slot = CRC16(key) mod 16384，
 * 所以 key 的<b>前缀结构</b>直接决定了哪些操作能做、哪些会被拒绝。</p>
 *
 * <p>本类用真实写读来对比三种设计：</p>
 * <ol>
 *   <li><b>反例一：把可变数据拼进 key</b>——{@code user:{id}:{timestamp}}。
 *       同一个用户每秒一个新 key，既没法整片删除，TTL 也管不住，Redis 里全是碎片。</li>
 *   <li><b>反例二：没有 hash tag，多 key 操作跨 slot</b>——{@code cart:1001} 与
 *       {@code cart:1002} 落在随机 slot，想在服务端做 {@code SUNION} 就跨 slot 了。
 *       正确写法是 hash tag：{@code cart:{1001}:items}，花括号里的内容参与哈希，
 *       于是同一用户的多个 key 一定同 slot。</li>
 *   <li><b>正例：三段式 {@code 业务:实体:标识}</b>——层级清晰、能用 {@code SCAN MATCH}
 *       按前缀捞、能整片 TTL、能在 Cluster 下按业务划分 slot 分布。</li>
 * </ol>
 *
 * <p>为什么用 {@code SCAN} 而不是 {@code KEYS}：{@code KEYS} 是 O(N) 且阻塞单线程，
 * 生产上执行一次就可能把整个实例卡住几百毫秒；{@code SCAN} 是游标式的增量遍历，
 * 每次只取一小批，代价是"可能重复返回、期间新增的 key 可能看不到"。</p>
 */
@Service
public class KeyDesignLab {

    private static final Logger log = LoggerFactory.getLogger(KeyDesignLab.class);

    /** 本实验专用前缀，跑完可以整片清掉，不会误伤业务 key。 */
    public static final String LAB_PREFIX = "lab:keydesign:";

    private final StringRedisTemplate redis;

    /**
     * 这里注入的是 {@link StringRedisTemplate}，但保留 {@link RedisTemplate} 的类型引用
     * 只是为了说明一件事：platform-common 的 CacheAutoConfiguration 提供的是
     * StringRedisTemplate（value 一律是 String，序列化用 UTF-8），
     * 这样 key 在 redis-cli 里可读、也能被别的语言直接消费。
     */
    @Autowired(required = false)
    private RedisTemplate<String, String> rawTemplate;

    public KeyDesignLab(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 跑一遍三种设计的对照实验，返回每个方案的 key 列表与结论。
     *
     * @param userId 模拟的用户 id
     */
    public Map<String, Object> run(int userId) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        cleanup();

        // ---------- 方案 A：把时间戳拼进 key（反例） ----------
        List<String> badKeys = new ArrayList<String>();
        for (int i = 0; i < 5; i++) {
            String key = LAB_PREFIX + "bad:user:" + userId + ":" + System.currentTimeMillis() + ":" + i;
            redis.opsForValue().set(key, "v" + i);
            badKeys.add(key);
        }

        // ---------- 方案 B：没有 hash tag（反例） ----------
        List<String> noTagKeys = new ArrayList<String>();
        for (int uid = 1001; uid <= 1003; uid++) {
            String key = LAB_PREFIX + "notag:cart:" + uid + ":items";
            redis.opsForValue().set(key, "item-of-" + uid);
            noTagKeys.add(key);
        }

        // ---------- 方案 C：三段式 + hash tag（正例） ----------
        List<String> goodKeys = new ArrayList<String>();
        for (int uid = 1001; uid <= 1003; uid++) {
            // {uid} 是 hash tag：只有花括号内的内容参与 CRC16
            String key = LAB_PREFIX + "good:cart:{" + uid + "}:items";
            redis.opsForValue().set(key, "item-of-" + uid);
            redis.expire(key, 600L, java.util.concurrent.TimeUnit.SECONDS);
            goodKeys.add(key);
        }

        out.put("userId", Integer.valueOf(userId));
        out.put("badDesign", plan("把时间戳拼进 key", badKeys,
                "同一用户每次操作都产生新 key。既不能整片删除，也无法用 TTL 兜底；"
                        + "Redis 内存里全是再也不会被读到的碎片。"));
        out.put("noHashTag", plan("多 key 但没 hash tag", noTagKeys,
                "cart:1001 / cart:1002 / cart:1003 的 CRC16 落在不同 slot。"
                        + "Cluster 下想对它们做 SUNION / MGET / 事务会直接报 CROSSSLOT。"));
        out.put("goodDesign", plan("三段式 + hash tag", goodKeys,
                "business:entity:{tag}:field —— 层级可读、能按前缀 SCAN、能整片 TTL；"
                        + "花括号里的 1001 参与哈希，同一用户的多个 key 必落同一 slot，"
                        + "多 key 操作因此合法。"));

        // ---------- 顺带演示 SCAN 与 KEYS 的差别 ----------
        Map<String, Object> scanDemo = new LinkedHashMap<String, Object>();
        int scanned = 0;
        int batches = 0;
        org.springframework.data.redis.core.Cursor<byte[]> cursor = null;
        try {
            cursor = redis.getConnectionFactory().getConnection().scan(
                    org.springframework.data.redis.core.ScanOptions.scanOptions()
                            .match(LAB_PREFIX + "good:cart:*")
                            .count(100)
                            .build());
            while (cursor.hasNext()) {
                cursor.next();
                scanned++;
                if (scanned % 100 == 0) {
                    batches++;
                }
            }
        } catch (Exception e) {
            log.warn("SCAN 失败：{}", e.toString());
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Exception ignore) {
                    // 关游标失败不影响结论
                }
            }
        }
        scanDemo.put("matched", Integer.valueOf(scanned));
        scanDemo.put("batchesOf100", Integer.valueOf(batches + (scanned % 100 == 0 ? 0 : 1)));
        scanDemo.put("whyScan", "SCAN 是游标式增量遍历，每次只取 count 条，不阻塞单线程；"
                + "KEYS 是一次性全量扫描且 O(N)，生产上一执行就可能卡住整个实例。"
                + "SCAN 的代价：可能返回重复 key，且遍历期间新增的 key 不保证被看到。");
        out.put("scanDemo", scanDemo);

        out.put("summary", "结论：key 里只放<b>稳定标识</b>（业务名、实体类型、主键），"
                + "不放时间戳、不放随机数、不放会变的状态；"
                + "需要多 key 原子操作时用 {hashTag} 把它们拴到同一个 slot。");

        cleanup();
        return out;
    }

    /**
     * 统计当前库里的 key 数量与内存占用，用于页面顶部的状态卡。
     */
    public Map<String, Object> state() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        try {
            Properties info = redis.execute((org.springframework.data.redis.core.RedisCallback<Properties>) connection ->
                    connection.serverCommands().info("memory"));
            if (info != null) {
                out.put("usedMemoryHuman", info.getProperty("used_memory_human"));
                out.put("maxmemoryHuman", info.getProperty("maxmemory_human"));
            }
            Properties keyspace = redis.execute((org.springframework.data.redis.core.RedisCallback<Properties>) connection ->
                    connection.serverCommands().info("keyspace"));
            Map<String, Object> dbs = new LinkedHashMap<String, Object>();
            if (keyspace != null) {
                for (String name : keyspace.stringPropertyNames()) {
                    dbs.put(name, keyspace.getProperty(name));
                }
            }
            out.put("keyspace", dbs);
        } catch (Exception e) {
            out.put("error", e.toString());
        }
        out.put("connected", Boolean.valueOf(redis.getConnectionFactory() != null));
        out.put("labPrefix", LAB_PREFIX);
        // 页面顶部要显示"本页实验 key 有几个"，用 SCAN 数一下 lab:* ——
        // 不用 DBSIZE 是因为同一个 db0 里还有别的程序的 key，DBSIZE 会把它们算进来。
        out.put("labKeyCount", Integer.valueOf(countKeys("lab:*")));
        return out;
    }

    /**
     * 用 SCAN 数匹配前缀的 key 数量。
     *
     * <p>刻意写成 {@code COUNT 500} 的批量遍历而不是 {@code KEYS}：
     * 这个接口挂在 /redis/state 上会被页面每 5 秒调一次，
     * 用 KEYS 的话页面开着就等于每 5 秒阻塞一次 Redis 单线程。</p>
     */
    public int countKeys(String pattern) {
        int n = 0;
        org.springframework.data.redis.core.Cursor<byte[]> cursor = null;
        try {
            cursor = redis.getConnectionFactory().getConnection().scan(
                    org.springframework.data.redis.core.ScanOptions.scanOptions()
                            .match(pattern)
                            .count(500)
                            .build());
            while (cursor.hasNext()) {
                cursor.next();
                n++;
            }
        } catch (Exception e) {
            log.warn("SCAN 统计 key 数量失败，pattern={}，原因={}", pattern, e.toString());
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Exception ignore) {
                    // 关闭游标失败不影响计数结果
                }
            }
        }
        return n;
    }

    private Map<String, Object> plan(String name, List<String> keys, String verdict) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("sampleKeys", keys);
        m.put("verdict", verdict);
        return m;
    }

    /** 清掉本实验写下的 key，避免污染库。 */
    public int cleanup() {
        int deleted = 0;
        org.springframework.data.redis.core.Cursor<byte[]> cursor = null;
        try {
            cursor = redis.getConnectionFactory().getConnection().scan(
                    org.springframework.data.redis.core.ScanOptions.scanOptions()
                            .match(LAB_PREFIX + "*")
                            .count(200)
                            .build());
            List<String> batch = new ArrayList<String>();
            while (cursor.hasNext()) {
                batch.add(new String(cursor.next(), "UTF-8"));
                if (batch.size() >= 200) {
                    deleted += deleteBatch(batch);
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                deleted += deleteBatch(batch);
            }
        } catch (Exception e) {
            log.warn("清理实验 key 失败：{}", e.toString());
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Exception ignore) {
                    // 忽略
                }
            }
        }
        return deleted;
    }

    private int deleteBatch(List<String> keys) {
        if (keys.isEmpty()) {
            return 0;
        }
        Long n = redis.delete(keys);
        return n == null ? 0 : n.intValue();
    }

    /**
     * Redis 版本与拓扑信息。Cluster 模式下 {@code cluster_enabled:1}，
     * 这时 cross-slot 的多 key 操作才会真的被拒绝。
     */
    public Map<String, Object> serverInfo() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        try {
            Properties info = redis.execute((org.springframework.data.redis.core.RedisCallback<Properties>) connection ->
                    connection.serverCommands().info("server"));
            if (info != null) {
                out.put("version", info.getProperty("redis_version"));
                out.put("mode", info.getProperty("redis_mode"));
                out.put("os", info.getProperty("os"));
                out.put("tcpPort", info.getProperty("tcp_port"));
            }
            Properties cluster = redis.execute((org.springframework.data.redis.core.RedisCallback<Properties>) connection ->
                    connection.serverCommands().info("cluster"));
            if (cluster != null) {
                out.put("clusterEnabled", cluster.getProperty("cluster_enabled"));
            }
        } catch (Exception e) {
            out.put("error", e.toString());
        }
        return out;
    }
}
