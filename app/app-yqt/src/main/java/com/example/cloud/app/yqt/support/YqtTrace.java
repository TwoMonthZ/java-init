package com.example.cloud.app.yqt.support;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;

import org.springframework.stereotype.Component;

import com.example.cloud.app.yqt.config.YqtProperties;

/**
 * 联调痕迹：把关键步骤追加写入一个普通文本文件。
 *
 * <p>原项目的动机很实际：EOS 的 {@code com.eos.system.log} 只往控制台输出，不落文件，
 * 现场排查"待办到底有没有发出去"时看不到任何痕迹。这里保留同样的开关，
 * 只是配置来源从字典换成 yml 的 {@code yqt.trace-file}。</p>
 *
 * <p><b>路径只解析一次</b>：2026-11-04 在现场遇到过 EOS 字典服务死锁
 * （DictManager.reloadAllDict 持锁打日志，日志输出阻塞导致锁不释放），
 * 那时每一次读字典都会挂住。埋点属于辅助功能，不能把业务请求拖死，
 * 所以路径解析一次后固定下来；解析失败直接禁用痕迹。</p>
 */
@Component
public class YqtTrace {

    private final YqtProperties cfg;

    private final Object lock = new Object();
    private volatile String path;
    private volatile boolean resolved;

    public YqtTrace(YqtProperties cfg) {
        this.cfg = cfg;
    }

    /** 写一行痕迹；任何异常都吞掉，不影响主流程 */
    public void trace(String msg) {
        String p = path();
        if (p == null) {
            return;
        }
        try {
            File f = new File(p);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date())
                    + " [" + Thread.currentThread().getName() + "] " + msg + "\r\n";
            FileOutputStream fos = new FileOutputStream(f, true);
            try {
                fos.write(line.getBytes("UTF-8"));
                fos.flush();
            } finally {
                fos.close();
            }
        } catch (Throwable ignore) {
            // 痕迹失败不影响业务
        }
    }

    /** 当前痕迹文件路径，供演示页展示 */
    public String currentPath() {
        return path();
    }

    private String path() {
        if (resolved) {
            return path;
        }
        synchronized (lock) {
            if (resolved) {
                return path;
            }
            String p = null;
            try {
                p = cfg.getTraceFile();
            } catch (Throwable ignore) {
                p = null;
            }
            if (YqtProperties.isBlank(p)) {
                // 没配就落系统临时目录，保证痕迹一定写得出来
                p = System.getProperty("java.io.tmpdir") + File.separator + "yqt_trace.log";
            }
            path = p;
            resolved = true;
            return path;
        }
    }
}
