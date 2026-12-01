package com.example.cloud.lab.ops.deploy;

import com.example.cloud.lab.ops.config.OpsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 部署文档服务：<b>把「运维脚本」当成产品的一部分来交付</b>。
 *
 * <h3>为什么要有这个类</h3>
 * <p>JD 第 8 条要求「部署步骤、踩坑结论写成文档」。现实里这类文档的下场通常是：
 * 写在 Confluence 里、三个月后链接失效；或者散落在某个人的 Home 目录，
 * 人一离职就没人会部署了。<b>本实验把脚本放在仓库的 {@code deploy/} 下，
 * 再让应用自己提供一个读取接口</b>——这样「文档」和「代码」同一次提交、
 * 同一个版本号，永远不会出现「文档说的是 v1、跑的是 v3」。</p>
 *
 * <h3>安全：为什么必须有白名单（这是本类唯一真正重要的一行代码）</h3>
 * <p>如果直接把 URL 里的 {@code name} 拼到路径上，攻击者只要请求
 * {@code /ops/deploy/scripts/..%2f..%2f..%2fetc%2fpasswd}
 * （或 Windows 上的 {@code ..\..\config\application.yml}），
 * 就能把服务器上的任意文件读出来——这叫<b>目录穿越（Path Traversal）</b>，
 * 是 OWASP 常年上榜的漏洞。</p>
 * <p>防它的正确姿势不是「过滤 {@code ..} 字符串」（这是黑名单，永远绕得过：
 * URL 编码、{@code ....//}、Windows 的 {@code ..\}、Unicode 变体……），而是<b>白名单</b>：
 * 只允许读取我在 {@link #PURPOSES} 里显式登记过的那几个文件名，
 * 名字里只要有一个字符对不上就直接拒绝。<b>白名单永远赢，因为攻击者无法构造
 * 一个不在名单里的合法名字。</b>双重保险：{@link #resolve()} 还会校验
 * 解析后的绝对路径仍以 deploy 目录开头（防符号链接）。</p>
 */
@Service
public class DeployDocService {

    private static final Logger log = LoggerFactory.getLogger(DeployDocService.class);

    /** 单文件最多读 512KB：部署脚本都是几 KB，超过说明看错文件了 */
    private static final int MAX_BYTES = 512 * 1024;

    /**
     * 白名单 + 每个文件「干什么、为什么这么写」。
     * <p>用 LinkedHashMap 保持 README 在最后的顺序（读者先看脚本再看总说明也符合习惯）。
     * 这里的 purpose 会直接显示在页面的文件列表里，所以写成一句话，不要写「见 README」。</p>
     */
    private static final Map<String, String> PURPOSES;

    static {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("start-service.sh",
                "启动服务：nohup 后台拉起 + 写 PID 文件 + 等健康检查通过才返回 0（避免 CI 里「启动了」但其实是失败）");
        m.put("stop-service.sh",
                "优雅停机：kill -15 给 Spring 的 @PreDestroy 与 GracefulShutdown 机会，等 30 秒不退再 kill -9；直接 -9 会在 Nacos 留下幽灵实例");
        m.put("healthcheck.sh",
                "三探针巡检：curl /ops/health/live 与 /ops/health/ready，全 UP 才 exit 0，可直接给 k8s、crontab、发布流水线调用");
        m.put("log-rotate.sh",
                "按天切分日志并保留 7 天：把 app.log 复制成 app.log.2026-12-01 后用 : > app.log 原地截断（不能 rm，rm 之后 java 进程还在往被删除的 inode 写，磁盘不释放）");
        m.put("Dockerfile",
                "多阶段构建：maven:3.8-jdk-8 里编译 → openjdk:8-jre-slim 里运行，运行镜像只有 90MB 左右；非 root 用户 + HEALTHCHECK");
        m.put("docker-compose.yml",
                "一键起依赖：mysql8 + redis + nacos + 两个业务服务，用 depends_on + healthcheck 保证「依赖真的能连上」再启动业务");
        m.put("README.md",
                "总说明：每个脚本怎么用、参数是什么、踩过哪些坑（含生产事故复盘）");
        PURPOSES = Collections.unmodifiableMap(m);
    }

    private final OpsProperties props;
    private volatile File cachedDir;

    public DeployDocService(OpsProperties props) {
        this.props = props;
    }

    /** 白名单文件名（页面上的列表就靠它） */
    public Set<String> allowedNames() {
        return new LinkedHashSet<String>(PURPOSES.keySet());
    }

    /**
     * 定位 deploy 目录。
     *
     * <p>这里有个真实的坑：{@code System.getProperty("user.dir")} 取决于<b>你怎么启动的</b>——
     * IDEA 里跑 main 时是模块目录（{@code lab/lab-ops}），
     * {@code java -jar} 时是 {@code java} 命令执行时所在的目录（可能是任何地方），
     * 在项目根跑 {@code mvn spring-boot:run} 时又是根目录。
     * 所以不能写死一层 {@code ../deploy}，要按候选列表逐个探测。</p>
     */
    public synchronized File deployDir() {
        if (cachedDir != null) {
            return cachedDir;
        }
        List<File> candidates = new ArrayList<File>();
        String configured = props.getDeployDir();
        if (configured != null && !configured.trim().isEmpty()) {
            candidates.add(new File(configured.trim()));
        }
        File cwd = new File(System.getProperty("user.dir", "."));
        candidates.add(new File(cwd, "deploy"));          // 在项目根启动
        candidates.add(new File(cwd, "../deploy"));       // 在 lab/lab-ops 启动
        candidates.add(new File(cwd, "../../deploy"));    // 在 lab 启动
        candidates.add(new File(cwd, "../../../deploy"));
        for (File f : candidates) {
            if (f.isDirectory()) {
                cachedDir = f.getAbsoluteFile();
                log.info("deploy 目录定位成功: {}", cachedDir);
                return cachedDir;
            }
        }
        // 一个都没有：返回「最可能」的那个，让接口返回友好错误而不是 500
        cachedDir = new File(cwd, "../../deploy").getAbsoluteFile();
        log.warn("deploy 目录未找到，候选={}，回退为 {}", candidates, cachedDir);
        return cachedDir;
    }

    /**
     * 列出 deploy 下的文件：{@code {name, size, lines, purpose, exists}}。
     *
     * <p><b>为什么返回 size 和 lines 而不是返回内容</b>：页面要做「列表 → 点击看全文」的交互，
     * 列表里带全文会让首屏拉几百 KB 的无用数据。
     * 同时 size/lines 本身就是有用的信息——一个 3000 行的启动脚本，
     * 说明它已经失控了，该拆了。</p>
     */
    public List<Map<String, Object>> list() {
        File dir = deployDir();
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Map.Entry<String, String> e : PURPOSES.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            String name = e.getKey();
            File f = new File(dir, name);
            item.put("name", name);
            item.put("purpose", e.getValue());
            item.put("exists", f.isFile());
            if (f.isFile()) {
                item.put("size", f.length());
                // 行数要读内容才知道，这里只对存在的文件读一次；7 个小文件无所谓
                String content = readQuietly(f);
                item.put("lines", content == null ? -1 : countLines(content));
            } else {
                item.put("size", 0L);
                item.put("lines", -1);
            }
            out.add(item);
        }
        return out;
    }

    /** 读白名单文件的全文 */
    public String read(String name) throws IOException {
        if (!PURPOSES.containsKey(name)) {
            // 关键：这里抛的是 IllegalArgumentException，Controller 会转成 400，
            // 而不是把 FileNotFoundException 的绝对路径回显给攻击者（回显路径也是信息泄露）
            throw new IllegalArgumentException("不允许读取的文件: " + name);
        }
        File dir = deployDir();
        File f = new File(dir, name);
        String canonicalDir = dir.getCanonicalPath();
        String canonicalFile = f.getCanonicalPath();
        // 双保险：即使有人用符号链接把 deploy/xxx 指向 /etc/shadow，
        // getCanonicalPath 也会暴露真实路径，这里就拦住了
        if (!canonicalFile.startsWith(canonicalDir + File.separator)) {
            throw new IllegalArgumentException("路径越界: " + name);
        }
        if (!f.isFile()) {
            throw new java.io.FileNotFoundException("文件不存在: " + name + "（deploy 目录: " + dir + "）");
        }
        if (f.length() > MAX_BYTES) {
            throw new IOException("文件过大，拒绝读取: " + f.length() + " bytes");
        }
        return readQuietly(f);
    }

    private static String readQuietly(File f) {
        if (!f.isFile()) {
            return null;
        }
        InputStream in = null;
        ByteArrayOutputStream bos = null;
        try {
            in = new FileInputStream(f);
            bos = new ByteArrayOutputStream((int) Math.min(f.length() + 16, MAX_BYTES));
            byte[] buf = new byte[4096];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BYTES) {
                    break;
                }
                bos.write(buf, 0, n);
            }
            // 强制 UTF-8：即使机器默认编码是 GBK，也不会把中文注释读成乱码
            return bos.toString("UTF-8");
        } catch (UnsupportedEncodingException e) {
            return null;
        } catch (IOException e) {
            return null;
        } finally {
            closeQuietly(in);
            closeQuietly(bos);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignore) {
                // 读文件失败已在上层处理，关闭异常没有额外价值
            }
        }
    }

    /** 行数统计：不按 {@code split("\n")}（大文件会造出一堆临时字符串），逐字符数 */
    private static int countLines(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int lines = 1;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') {
                lines++;
            }
        }
        // 末行没有换行符时上面的算法会多算 0 还是 1？'a\n' → lines=2 但实际只有 1 行内容。
        // 所以末尾是 '\n' 就减 1，这是 wc -l 的语义（数的是换行符个数）。
        if (s.charAt(s.length() - 1) == '\n') {
            lines--;
        }
        return lines;
    }

    /** 各文件用途（页面「说明」列用） */
    public Map<String, String> purposes() {
        return PURPOSES;
    }

    /** 供 /ops/state 显示「deploy 目录找到了没、文件齐不齐」 */
    public Map<String, Object> status() {
        File dir = deployDir();
        int present = 0;
        for (String name : PURPOSES.keySet()) {
            if (new File(dir, name).isFile()) {
                present++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("dir", dir.getAbsolutePath());
        out.put("dirExists", dir.isDirectory());
        out.put("expected", PURPOSES.size());
        out.put("present", present);
        out.put("missing", missing(dir));
        return out;
    }

    private List<String> missing(File dir) {
        List<String> out = new ArrayList<String>();
        for (String name : PURPOSES.keySet()) {
            if (!new File(dir, name).isFile()) {
                out.add(name);
            }
        }
        return out;
    }

    /** 便于测试：不依赖部署目录，纯校验白名单逻辑 */
    public static boolean isAllowed(String name) {
        return name != null && PURPOSES.containsKey(name);
    }

    /** 允许的扩展名（仅供 README 说明，不参与安全判断） */
    public List<String> allowedExtensions() {
        return Arrays.asList(".sh", ".yml", ".yaml", ".md", "");
    }
}
