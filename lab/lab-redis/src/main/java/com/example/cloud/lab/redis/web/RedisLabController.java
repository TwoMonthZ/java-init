package com.example.cloud.lab.redis.web;

import com.example.cloud.lab.redis.config.RedisLabProperties;
import com.example.cloud.lab.redis.service.DelayQueueLab;
import com.example.cloud.lab.redis.service.KeyDesignLab;
import com.example.cloud.lab.redis.service.LuaLab;
import com.example.cloud.lab.redis.service.PipelineLab;
import com.example.cloud.platform.common.api.ApiResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Redis 深水区实验台的 HTTP 控制面。
 *
 * <pre>
 * 网关 8088 的 /redis/** 转发到这里（8184），所以页面用相对路径就能调。
 * 所有响应统一 {code,msg,data,service,timestamp}，前端只认 code==200。
 * </pre>
 */
@RestController
@RequestMapping("/redis")
public class RedisLabController {

    private static final Logger log = LoggerFactory.getLogger(RedisLabController.class);

    private final KeyDesignLab keyDesignLab;
    private final LuaLab luaLab;
    private final PipelineLab pipelineLab;
    private final DelayQueueLab delayQueueLab;
    private final RedisLabProperties props;
    private final ObjectMapper objectMapper;

    /** 用 @Value 而不是 System.getProperty("server.port")：端口来自 yml 时后者是 null。 */
    @Value("${server.port:8184}")
    private int port;

    public RedisLabController(KeyDesignLab keyDesignLab,
                              LuaLab luaLab,
                              PipelineLab pipelineLab,
                              DelayQueueLab delayQueueLab,
                              RedisLabProperties props,
                              ObjectMapper objectMapper) {
        this.keyDesignLab = keyDesignLab;
        this.luaLab = luaLab;
        this.pipelineLab = pipelineLab;
        this.delayQueueLab = delayQueueLab;
        this.props = props;
        this.objectMapper = objectMapper;
    }

    // ==================================================================
    // 状态
    // ==================================================================

    @RequestMapping(value = "/state", method = RequestMethod.GET)
    public ApiResult<Map<String, Object>> state() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("service", "lab-redis");
        data.put("port", Integer.valueOf(port));
        data.put("labProps", propsView());
        try {
            data.put("server", keyDesignLab.serverInfo());
            data.put("memory", keyDesignLab.state());
            // 概览页有一张「排队中的延迟任务」卡片，这里顺带给出队列长度，
            // 免得页面为了一个数字再去调一次 /lab/delay/state。
            Map<String, Object> delay = delayQueueLab.state();
            data.put("delayQueueSize", delay.get("queueSize"));
            data.put("delayNextDueInText", delay.get("nextDueInText"));
        } catch (RuntimeException e) {
            // Redis 挂了不该让页面白屏：返回错误信息，页面仍能显示"Redis 未连接"
            data.put("error", e.toString());
        }
        data.put("now", Long.valueOf(System.currentTimeMillis()));
        return ApiResult.ok(data).withService("lab-redis");
    }

    private Map<String, Object> propsView() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("luaInitialStock", Integer.valueOf(props.getLuaInitialStock()));
        m.put("luaConcurrency", Integer.valueOf(props.getLuaConcurrency()));
        m.put("pipelineCount", Integer.valueOf(props.getPipelineCount()));
        m.put("pipelineBatchSize", Integer.valueOf(props.getPipelineBatchSize()));
        m.put("delayPollIntervalMs", Long.valueOf(props.getDelayPollIntervalMs()));
        return m;
    }

    // ==================================================================
    // 实验一：key 设计
    // ==================================================================

    @RequestMapping(value = "/lab/key-design", method = RequestMethod.GET)
    public ApiResult<Map<String, Object>> keyDesign(
            @RequestParam(value = "userId", defaultValue = "1001") int userId) {
        return ApiResult.ok(keyDesignLab.run(userId)).withService("lab-redis");
    }

    // ==================================================================
    // 实验二：Lua 原子性
    // ==================================================================

    /** 一次跑完"非原子 vs Lua"两组对照，直接给结论。 */
    @RequestMapping(value = "/lab/lua/compare", method = RequestMethod.POST)
    public ApiResult<Map<String, Object>> luaCompare(@RequestBody(required = false) String body) {
        Map<String, Object> req = parse(body);
        int stock = intOr(req, "initialStock", props.getLuaInitialStock());
        int concurrency = intOr(req, "concurrency", props.getLuaConcurrency());
        int rounds = intOr(req, "rounds", 1);
        try {
            return ApiResult.ok(luaLab.compare(stock, concurrency, rounds)).withService("lab-redis");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ApiResult.<Map<String, Object>>fail(500, "Lua 对照实验被中断").withService("lab-redis");
        }
    }

    /** 只跑非原子版，用来看"它到底超卖到什么程度"。 */
    @RequestMapping(value = "/lab/lua/non-atomic", method = RequestMethod.POST)
    public ApiResult<Map<String, Object>> luaNonAtomic(@RequestBody(required = false) String body) {
        Map<String, Object> req = parse(body);
        int stock = intOr(req, "initialStock", props.getLuaInitialStock());
        int concurrency = intOr(req, "concurrency", props.getLuaConcurrency());
        int attempts = intOr(req, "attempts", stock + stock / 2);
        try {
            return ApiResult.ok(luaLab.nonAtomicRun(attempts, stock, concurrency)).withService("lab-redis");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ApiResult.<Map<String, Object>>fail(500, "实验被中断").withService("lab-redis");
        }
    }

    /** 只跑 Lua 版，用来看"它永远不超卖"。 */
    @RequestMapping(value = "/lab/lua/lua", method = RequestMethod.POST)
    public ApiResult<Map<String, Object>> luaAtomic(@RequestBody(required = false) String body) {
        Map<String, Object> req = parse(body);
        int stock = intOr(req, "initialStock", props.getLuaInitialStock());
        int concurrency = intOr(req, "concurrency", props.getLuaConcurrency());
        int attempts = intOr(req, "attempts", stock + stock / 2);
        try {
            return ApiResult.ok(luaLab.luaDeduct(attempts, stock, concurrency)).withService("lab-redis");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ApiResult.<Map<String, Object>>fail(500, "实验被中断").withService("lab-redis");
        }
    }

    /** 页面要展示脚本源码，单独给一个只读接口。 */
    @RequestMapping(value = "/lab/lua/script", method = RequestMethod.GET)
    public ApiResult<Map<String, Object>> luaScript() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("source", luaLab.scriptSource());
        data.put("md5", luaLab.sha());
        data.put("note", "Spring Data Redis 会先发 EVALSHA(sha1)，遇到 NOSCRIPT 才回退发整个脚本，"
                + "并把脚本缓存到本地。所以第二次起网络上只传 40 字节的 sha1。");
        return ApiResult.ok(data).withService("lab-redis");
    }

    // ==================================================================
    // 实验三：Pipeline
    // ==================================================================

    @RequestMapping(value = "/lab/pipeline", method = RequestMethod.POST)
    public ApiResult<Map<String, Object>> pipeline(@RequestBody(required = false) String body) {
        Map<String, Object> req = parse(body);
        int count = intOr(req, "count", props.getPipelineCount());
        int batchSize = intOr(req, "batchSize", props.getPipelineBatchSize());
        try {
            return ApiResult.ok(pipelineLab.write(count, batchSize)).withService("lab-redis");
        } catch (RuntimeException e) {
            log.warn("pipeline 实验失败：{}", e.toString());
            return ApiResult.<Map<String, Object>>fail(500, "pipeline 实验失败：" + e.getMessage())
                    .withService("lab-redis");
        }
    }

    /** 演示 pipeline 不保证原子性：中间一条命令报错，其余照常执行。 */
    @RequestMapping(value = "/lab/pipeline/error-isolation", method = RequestMethod.POST)
    public ApiResult<Map<String, Object>> pipelineErrorIsolation() {
        return ApiResult.ok(pipelineLab.errorIsolation()).withService("lab-redis");
    }

    // ==================================================================
    // 实验四：延迟队列
    // ==================================================================

    @RequestMapping(value = "/lab/delay/submit", method = RequestMethod.POST)
    public ApiResult<Map<String, Object>> delaySubmit(@RequestBody(required = false) String body) {
        Map<String, Object> req = parse(body);
        String taskId = strOr(req, "taskId", "task-" + System.currentTimeMillis());
        long delayMs = longOr(req, "delayMs", 3000L);
        return ApiResult.ok(delayQueueLab.submit(taskId, delayMs)).withService("lab-redis");
    }

    @RequestMapping(value = "/lab/delay/poll", method = RequestMethod.POST)
    public ApiResult<Map<String, Object>> delayPoll() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        java.util.List<String> fired = delayQueueLab.poll();
        data.put("fired", fired);
        data.put("firedCount", Integer.valueOf(fired.size()));
        data.put("state", delayQueueLab.state());
        return ApiResult.ok(data).withService("lab-redis");
    }

    @RequestMapping(value = "/lab/delay/state", method = RequestMethod.GET)
    public ApiResult<Map<String, Object>> delayState() {
        return ApiResult.ok(delayQueueLab.state()).withService("lab-redis");
    }

    @RequestMapping(value = "/lab/delay/burst", method = RequestMethod.POST)
    public ApiResult<Map<String, Object>> delayBurst(@RequestBody(required = false) String body) {
        Map<String, Object> req = parse(body);
        int count = intOr(req, "count", 100);
        long delayMs = longOr(req, "delayMs", 2000L);
        return ApiResult.ok(delayQueueLab.burst(count, delayMs)).withService("lab-redis");
    }

    // ==================================================================
    // 管理
    // ==================================================================

    @RequestMapping(value = "/admin/reset", method = RequestMethod.POST)
    public ApiResult<Map<String, Object>> reset() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        int a = keyDesignLab.cleanup();
        int b = luaLab.cleanup();
        int c = pipelineLab.cleanup();
        int d = delayQueueLab.cleanup();
        data.put("deletedKeyDesign", Integer.valueOf(a));
        data.put("deletedLua", Integer.valueOf(b));
        data.put("deletedPipeline", Integer.valueOf(c));
        data.put("deletedDelay", Integer.valueOf(d));
        data.put("total", Integer.valueOf(a + b + c + d));
        return ApiResult.ok(data).withService("lab-redis");
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private Map<String, Object> parse(String body) {
        if (body == null || body.trim().isEmpty()) {
            return new LinkedHashMap<String, Object>();
        }
        try {
            Map<String, Object> m = objectMapper.readValue(body, Map.class);
            return m == null ? new LinkedHashMap<String, Object>() : m;
        } catch (Exception e) {
            throw new IllegalArgumentException("请求体不是合法 JSON：" + e.getMessage());
        }
    }

    private static int intOr(Map<String, Object> m, String key, int def) {
        Object v = m.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static long longOr(Map<String, Object> m, String key, long def) {
        Object v = m.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String strOr(Map<String, Object> m, String key, String def) {
        Object v = m.get(key);
        if (v == null) {
            return def;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }
}
