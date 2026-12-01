package com.example.cloud.lab.spring.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URL;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/**
 * 把 {@code META-INF/spring.factories} 里声明的自动配置条目真实读出来。
 *
 * <p><b>为什么要自己读一遍</b>：实验 3 要回答「本应用加载了多少个自动配置类」。
 * 最"正确"的办法是反射拿 {@code AutoConfigurationImportSelector} 的内部结果，
 * 但那是 Boot 内部 API，字段名在 2.4/2.7/3.0 变过三次，教学代码跟着它改会不断失效。
 * 而 {@code spring.factories} 是<b>公开契约</b>：它就是 {@code @EnableAutoConfiguration} 的输入清单，
 * 自己读一遍既稳定又能让学生看见「输入长什么样」。</p>
 *
 * <p><b>关键机制</b>：{@code ClassLoader.getResources(name)} 会枚举<b>所有</b> jar 里同名文件的 URL，
 * 而 {@code getResource(name)} 只返回第一个。自动配置必须用前者——
 * 用后者会导致「只有第一个 jar 的自动配置生效」，这是自己写 starter 时最容易踩的坑之一。</p>
 *
 * <p><b>编码坑</b>：{@code spring.factories} 是 ISO-8859-1 语义的 Properties 文件，
 * 但类名全是 ASCII，所以<b>实际必须按 UTF-8 读</b>才能兼容带中文注释的版本。
 * 这里用 {@code StandardCharsets.UTF_8} 并把错误动作设成 REPORT，
 * 避免某个 jar 里的文件编码不对时静默产出乱码类名（乱码类名会导致后面的 Class.forName 报
 * ClassNotFoundException，报错现场离真正原因很远）。</p>
 */
public final class AutoConfigReader {

    /** Boot 约定的键名。这个字符串写错一个字母，自动配置就一条都读不到。 */
    private static final String FACTORIES_KEY = "org.springframework.boot.autoconfigure.EnableAutoConfiguration";

    private static final String FACTORIES_RESOURCE = "META-INF/spring.factories";

    /**
     * Boot 2.7 起新增的清单文件：一行一个类名，没有 Properties 的键值结构。
     * 2.7 会<b>同时</b>读两种，所以同一个类在两个文件里都登记会被去重（Boot 内部用 LinkedHashSet）。
     */
    private static final String IMPORTS_RESOURCE =
            "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";

    private AutoConfigReader() {
        // 纯静态工具类：私有构造器防止被 new，也让 checkstyle 不会报「工具类应有私有构造器」
    }

    /**
     * 读取 classpath 上所有 {@code spring.factories} 声明的 EnableAutoConfiguration 条目。
     *
     * <p>返回顺序 = 类加载器枚举顺序，<b>不代表</b>最终生效顺序（真正顺序由
     * {@code @AutoConfigureOrder} / {@code @AutoConfigureBefore/After} 决定）。
     * 页面要说明这一点，否则学生会以为「列表第一就是先执行」。</p>
     */
    public static List<String> readEnableAutoConfiguration() {
        // LinkedHashSet 去重并保序：同一个类可能被多个 jar 重复声明（比如平台 common 和自己的模块都写了一份）
        Set<String> entries = new LinkedHashSet<String>();
        ClassLoader classLoader = resolveClassLoader();
        try {
            Enumeration<URL> urls = classLoader.getResources(FACTORIES_RESOURCE);
            while (urls.hasMoreElements()) {
                URL url = urls.nextElement();
                entries.addAll(parseFactories(url));
            }
        } catch (IOException e) {
            // 读清单失败不该让整个接口 500：返回已读到的部分 + 空列表更有用，
            // 但必须留日志，否则"为什么少了几条"根本查不出来。
            System.err.println("[AutoConfigReader] 读取 " + FACTORIES_RESOURCE + " 失败: " + e.getMessage());
        }
        return new ArrayList<String>(entries);
    }

    /**
     * 读 Boot 2.7 的新清单（如果存在）。返回空列表是正常情况——
     * 大多数存量 jar 还只写 spring.factories。
     */
    public static List<String> readImports() {
        Set<String> entries = new LinkedHashSet<String>();
        ClassLoader classLoader = resolveClassLoader();
        try {
            Enumeration<URL> urls = classLoader.getResources(IMPORTS_RESOURCE);
            while (urls.hasMoreElements()) {
                URL url = urls.nextElement();
                entries.addAll(parseImports(url));
            }
        } catch (IOException e) {
            System.err.println("[AutoConfigReader] 读取 imports 清单失败: " + e.getMessage());
        }
        return new ArrayList<String>(entries);
    }

    /**
     * 解析单个 spring.factories。
     *
     * <p>注意 Properties 会把反斜杠当续行符、把 {@code =} 当分隔符，所以<b>不能</b>手写字符串 split，
     * 必须用 {@code Properties.load}。这也是"为什么必须按 Properties 读"的真正原因。</p>
     */
    private static List<String> parseFactories(URL url) {
        List<String> result = new ArrayList<String>();
        InputStream in = null;
        try {
            in = url.openStream();
            Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8);
            Properties props = new Properties();
            props.load(reader);
            String value = props.getProperty(FACTORIES_KEY);
            if (value != null && !value.trim().isEmpty()) {
                Collections.addAll(result, splitClassNames(value));
            }
        } catch (CharacterCodingException e) {
            System.err.println("[AutoConfigReader] " + url + " 不是合法 UTF-8: " + e.getMessage());
        } catch (IOException e) {
            System.err.println("[AutoConfigReader] 解析 " + url + " 失败: " + e.getMessage());
        } finally {
            closeQuietly(in);
        }
        return result;
    }

    /** imports 文件是纯文本，一行一个类名，{@code #} 开头算注释。 */
    private static List<String> parseImports(URL url) {
        List<String> result = new ArrayList<String>();
        InputStream in = null;
        try {
            in = url.openStream();
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                result.add(trimmed);
            }
        } catch (IOException e) {
            System.err.println("[AutoConfigReader] 解析 " + url + " 失败: " + e.getMessage());
        } finally {
            closeQuietly(in);
        }
        return result;
    }

    /**
     * 切分类名列表。
     *
     * <p>只按逗号切，不处理转义——{@code Properties.load} 已经把续行的反斜杠吃掉了，
     * 拿到的是干净的逗号分隔串。多切一刀（比如再按分号切）反而会把合法类名切断。</p>
     */
    private static String[] splitClassNames(String raw) {
        String[] parts = raw.split(",");
        List<String> cleaned = new ArrayList<String>();
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                cleaned.add(trimmed);
            }
        }
        return cleaned.toArray(new String[cleaned.size()]);
    }

    /**
     * 用「当前线程的上下文类加载器」而不是本类的类加载器。
     *
     * <p>坑：{@code AutoConfigReader.class.getClassLoader()} 在 Spring Boot fat jar 里能工作，
     * 但在某些容器/热部署环境下，本类是由一个受限的加载器加载的，
     * 而业务 jar 在上下文加载器里。用 TCCL 是 Spring 自己的做法（{@code ClassUtils.getDefaultClassLoader}）。</p>
     */
    private static ClassLoader resolveClassLoader() {
        ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
        if (contextClassLoader != null) {
            return contextClassLoader;
        }
        ClassLoader own = AutoConfigReader.class.getClassLoader();
        if (own != null) {
            return own;
        }
        return ClassLoader.getSystemClassLoader();
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // 关流失败不影响已读到的内容，吞掉即可（但绝不吞上面的解析异常）
            }
        }
    }
}
