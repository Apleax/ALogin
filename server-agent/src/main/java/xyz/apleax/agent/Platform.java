package xyz.apleax.agent;

import java.util.Map;

/**
 * 平台差异：由 Paper 与 Velocity 各自实现
 *
 * @author Apleax
 */
public interface Platform {
    /**
     * 平台标识
     */
    String id();

    /**
     * 服务器显示名
     */
    String name();

    /**
     * 服务端版本
     */
    String version();

    /**
     * 游戏版本
     */
    String mcVersion();

    /**
     * 采集一次指标，在平台线程上调用
     */
    Map<String, Object> metrics();

    /**
     * 按固定周期调度任务
     */
    void schedule(Runnable task, long periodMillis);

    /**
     * 请求刷新在线玩家的皮肤：实现需自行切回平台线程，不等待结果、不回执
     */
    void refreshSkin(SkinRefresh refresh);

    void log(String message);
}
