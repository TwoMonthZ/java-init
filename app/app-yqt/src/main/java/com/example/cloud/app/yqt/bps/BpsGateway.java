package com.example.cloud.app.yqt.bps;

/**
 * BPS（EOS 工作流引擎）网关。
 *
 * <p>原代码直接调用 {@code BPSServiceClientFactory} 与 {@code DatabaseUtil}，
 * 换成这个接口后，集成代码不再依赖 EOS 运行时；真实现只要把这两个方法接到
 * BPS 的 {@code IBPSServiceClient} 上即可，业务侧的调用点不用改。</p>
 */
public interface BpsGateway {

    /** 流程实例状态：7=完成，8=终止，其余按处理中（与原代码的口径一致） */
    int queryProcessState(String processInstId);

    /** 把 BPS 待阅标记为已阅（回调线程里调用，调用方需自行抑制回环） */
    void confirmNotification(long notificationId);

    /** 删除 BPS 待阅 */
    void deleteNotification(long notificationId);
}
