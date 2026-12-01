package com.example.cloud.app.yqt.bps;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

/**
 * BPS 网关的数据库实现（MySQL8），用于演示 / 本地联调。
 *
 * <p>保留两样东西，让"链路断点"肉眼可见：</p>
 * <ul>
 *   <li>通知实例状态：推送时登记为 UNREAD，回调回写后变 READ / DELETED</li>
 *   <li>流程实例状态：我发起的要按流程状态推 END / REJECT / IN_PROGRESS</li>
 * </ul>
 *
 * <h3>微服务改造点</h3>
 * <p>原实现是两个 {@code ConcurrentHashMap} + 一个 {@code AtomicLong(1024)}：
 * 进程一重启状态就清空，多实例部署时 A 实例收到的回调 B 实例查不到。
 * 现在改为落 MySQL 表 {@code yqt_notification} / {@code yqt_process_state}，
 * 状态跨重启、跨实例一致，也方便直接查库定位"待阅到底回写没回写"。
 * 通知实例 ID 用 AUTO_INCREMENT，起点 1025（与原演示序号一致）。</p>
 */
@Component
public class DemoBpsGateway implements BpsGateway {

    private static final Logger log = LoggerFactory.getLogger(DemoBpsGateway.class);

    /** 演示环境租户 */
    private static final String TENANT = "default";

    private final JdbcTemplate jdbc;

    public DemoBpsGateway(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public int queryProcessState(String processInstId) {
        if (processInstId == null || processInstId.trim().length() == 0) {
            return 2;
        }
        try {
            List<Integer> list = jdbc.queryForList(
                    "SELECT STATE FROM yqt_process_state WHERE PROCESS_INST_ID = ?",
                    Integer.class, processInstId.trim());
            return list.isEmpty() ? 2 : list.get(0).intValue();
        } catch (RuntimeException e) {
            log.warn("[BPS] 查询流程状态失败，按未结束处理。流程实例={}，原因={}", processInstId, e.getMessage());
            return 2;
        }
    }

    @Override
    public void confirmNotification(long notificationId) {
        String old = findState(notificationId);
        upsertNotification(notificationId, "READ");
        log.info("[BPS] 待阅置为已阅。通知实例={}，原状态={}", notificationId, old);
    }

    @Override
    public void deleteNotification(long notificationId) {
        String old = findState(notificationId);
        upsertNotification(notificationId, "DELETED");
        log.info("[BPS] 待阅置为删除。通知实例={}，原状态={}", notificationId, old);
    }

    // ==================================================================
    // 演示辅助（生产实现不需要这些方法）
    // ==================================================================

    /** 演示：分配一个新的通知实例，初始为未读（返回 AUTO_INCREMENT 主键） */
    public long newNotification() {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO yqt_notification (STATE, TENANT_ID) VALUES ('UNREAD', ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, TENANT);
            return ps;
        }, kh);
        Number key = kh.getKey();
        long id = key == null ? 0L : key.longValue();
        log.info("[BPS] 新建待阅实例 notificationId={}", id);
        return id;
    }

    /** 演示：确保某个通知实例存在 */
    public void ensureNotification(long id) {
        try {
            Integer cnt = jdbc.queryForObject(
                    "SELECT COUNT(1) FROM yqt_notification WHERE NOTIFICATION_ID = ?", Integer.class, id);
            if (cnt == null || cnt.intValue() == 0) {
                jdbc.update("INSERT INTO yqt_notification (NOTIFICATION_ID, STATE, TENANT_ID) VALUES (?, 'UNREAD', ?)",
                        id, TENANT);
            }
        } catch (RuntimeException e) {
            log.warn("[BPS] 确保待阅实例存在失败。通知实例={}，原因={}", id, e.getMessage());
        }
    }

    /** 演示：设置流程实例状态 */
    public void setProcessState(String processInstId, int state) {
        if (processInstId == null || processInstId.trim().length() == 0) {
            return;
        }
        String id = processInstId.trim();
        try {
            int updated = jdbc.update(
                    "UPDATE yqt_process_state SET STATE = ? WHERE PROCESS_INST_ID = ?", state, id);
            if (updated == 0) {
                jdbc.update("INSERT INTO yqt_process_state (PROCESS_INST_ID, STATE, TENANT_ID) VALUES (?, ?, ?)",
                        id, state, TENANT);
            }
        } catch (RuntimeException e) {
            log.warn("[BPS] 设置流程状态失败。流程实例={}，原因={}", id, e.getMessage());
        }
    }

    /** 演示：当前所有通知实例状态（按 ID 升序） */
    public Map<Long, String> notificationSnapshot() {
        final Map<Long, String> sorted = new LinkedHashMap<Long, String>();
        jdbc.query("SELECT NOTIFICATION_ID, STATE FROM yqt_notification ORDER BY NOTIFICATION_ID",
                rs -> {
                    sorted.put(rs.getLong("NOTIFICATION_ID"), rs.getString("STATE"));
                });
        return sorted;
    }

    /** 演示：当前流程实例状态 */
    public Map<String, Integer> processSnapshot() {
        final Map<String, Integer> sorted = new LinkedHashMap<String, Integer>();
        jdbc.query("SELECT PROCESS_INST_ID, STATE FROM yqt_process_state ORDER BY PROCESS_INST_ID",
                rs -> {
                    sorted.put(rs.getString("PROCESS_INST_ID"), rs.getInt("STATE"));
                });
        return sorted;
    }

    /** 演示：清空 */
    public void reset() {
        jdbc.update("DELETE FROM yqt_notification");
        jdbc.update("DELETE FROM yqt_process_state");
        // 复位自增起点，让下次演示又从 1025 开始
        try {
            jdbc.execute("ALTER TABLE yqt_notification AUTO_INCREMENT = 1025");
        } catch (RuntimeException e) {
            log.warn("[BPS] 复位待阅自增起点失败（不影响功能）：{}", e.getMessage());
        }
    }

    // ==================================================================
    // 内部
    // ==================================================================

    private String findState(long notificationId) {
        try {
            List<String> list = jdbc.queryForList(
                    "SELECT STATE FROM yqt_notification WHERE NOTIFICATION_ID = ?",
                    String.class, notificationId);
            return list.isEmpty() ? null : list.get(0);
        } catch (RuntimeException e) {
            log.warn("[BPS] 查询待阅状态失败。通知实例={}，原因={}", notificationId, e.getMessage());
            return null;
        }
    }

    private void upsertNotification(long notificationId, String state) {
        int updated = jdbc.update("UPDATE yqt_notification SET STATE = ? WHERE NOTIFICATION_ID = ?",
                state, notificationId);
        if (updated == 0) {
            jdbc.update("INSERT INTO yqt_notification (NOTIFICATION_ID, STATE, TENANT_ID) VALUES (?, ?, ?)",
                    notificationId, state, TENANT);
        }
    }
}
