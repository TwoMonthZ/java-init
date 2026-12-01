package com.example.cloud.app.yqt.web;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * Mock 网关收到的请求记录，用于在演示页上直接看到"我方到底发了什么报文"。
 *
 * <p>排查"待办没推出去"时，第一步就是确认请求有没有发、报文长什么样；
 * 现场靠 trace 文件，这里靠一份内存队列。</p>
 */
@Component
public class MockCallLog {

    private static final int MAX = 60;

    private final LinkedList<Record> records = new LinkedList<Record>();
    private long seq = 0L;

    public synchronized void add(String method, String path, String query, String body, String response) {
        Record r = new Record();
        r.seq = ++seq;
        r.time = new SimpleDateFormat("HH:mm:ss.SSS").format(new Date());
        r.method = method;
        r.path = path;
        r.query = mask(query);
        r.body = body == null ? "" : body;
        r.response = response;
        records.addFirst(r);
        while (records.size() > MAX) {
            records.removeLast();
        }
    }

    /** 日志里不能出现完整 access_token */
    private static String mask(String query) {
        if (query == null) {
            return "";
        }
        int idx = query.indexOf("access_token=");
        if (idx < 0) {
            return query;
        }
        int end = query.indexOf('&', idx);
        return query.substring(0, idx) + "access_token=****"
                + (end < 0 ? "" : query.substring(end));
    }

    public synchronized List<Record> snapshot() {
        return new ArrayList<Record>(records);
    }

    public synchronized void clear() {
        records.clear();
        seq = 0L;
    }

    /** 一次网关调用的快照 */
    public static class Record {
        public long seq;
        public String time;
        public String method;
        public String path;
        public String query;
        public String body;
        public String response;
    }
}
