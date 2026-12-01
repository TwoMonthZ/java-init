package com.example.yqt.bps;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * BPS 网关的内存实现，仅用于演示 / 本地联调。
 *
 * <p>保留两样东西，让"链路断点"肉眼可见：</p>
 * <ul>
 *   <li>通知实例状态：推送时登记为 UNREAD，回调回写后变 READ / DELETED</li>
 *   <li>流程实例状态：我发起的要按流程状态推 END / REJECT / IN_PROGRESS</li>
 * </ul>
 */
@Component
public class DemoBpsGateway implements BpsGateway {

    private static final Logger log = LoggerFactory.getLogger(DemoBpsGateway.class);

    /** 流程实例状态：进程内演示用，7=完成 8=终止，默认 2=运行 */
    private final Map<String, Integer> processStates = new ConcurrentHashMap<String, Integer>();

    /** 通知实例状态：1024 -> UNREAD */
    private final Map<Long, String> notificationStates = new ConcurrentHashMap<Long, String>();

    /** 演示用自增 ID，模拟 BPS 生成的通知实例 ID */
    private final AtomicLong notificationSeq = new AtomicLong(1024L);

    @Override
    public int queryProcessState(String processInstId) {
        if (processInstId == null) {
            return 2;
        }
        Integer state = processStates.get(processInstId.trim());
        return state == null ? 2 : state.intValue();
    }

    @Override
    public void confirmNotification(long notificationId) {
        String old = notificationStates.put(notificationId, "READ");
        log.info("[BPS] 待阅置为已阅。通知实例={}，原状态={}", notificationId, old);
    }

    @Override
    public void deleteNotification(long notificationId) {
        String old = notificationStates.put(notificationId, "DELETED");
        log.info("[BPS] 待阅置为删除。通知实例={}，原状态={}", notificationId, old);
    }

    // ==================================================================
    // 演示辅助（生产实现不需要这些方法）
    // ==================================================================

    /** 演示：分配一个新的通知实例，初始为未读 */
    public long newNotification() {
        long id = notificationSeq.incrementAndGet();
        notificationStates.put(id, "UNREAD");
        return id;
    }

    /** 演示：确保某个通知实例存在 */
    public void ensureNotification(long id) {
        if (!notificationStates.containsKey(id)) {
            notificationStates.put(id, "UNREAD");
        }
    }

    /** 演示：设置流程实例状态 */
    public void setProcessState(String processInstId, int state) {
        if (processInstId != null) {
            processStates.put(processInstId.trim(), state);
        }
    }

    /** 演示：当前所有通知实例状态（按 ID 升序） */
    public Map<Long, String> notificationSnapshot() {
        Map<Long, String> sorted = new LinkedHashMap<Long, String>();
        java.util.List<Long> ids = new java.util.ArrayList<Long>(notificationStates.keySet());
        Collections.sort(ids);
        for (Long id : ids) {
            sorted.put(id, notificationStates.get(id));
        }
        return sorted;
    }

    /** 演示：当前流程实例状态 */
    public Map<String, Integer> processSnapshot() {
        return new LinkedHashMap<String, Integer>(processStates);
    }

    /** 演示：清空 */
    public void reset() {
        processStates.clear();
        notificationStates.clear();
        notificationSeq.set(1024L);
    }
}
