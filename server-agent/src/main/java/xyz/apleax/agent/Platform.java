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

    void log(String message);
}
