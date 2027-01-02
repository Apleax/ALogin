package xyz.apleax.ALogin.Service.Agent;

import org.noear.solon.Solon;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.Service.User.SkinPropertiesService;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 换肤后的游戏内刷新调度：按玩家防抖并在最短广播间隔后发送最新纹理
 * <p>
 * 每次成功切换只更新内存状态；真正广播时重新读取当前生效的皮肤属性，不携带某次旧点击的值。
 * 状态只在内存里，进程重启会丢弃尚未广播的刷新。
 *
 * @author Apleax
 */
@Managed
public class SkinRefreshScheduler {
    public static final String ENABLED_KEY = "agent.skin-refresh.enabled";
    public static final String DEBOUNCE_MS_KEY = "agent.skin-refresh.debounce-ms";
    public static final String MIN_INTERVAL_MS_KEY = "agent.skin-refresh.min-interval-ms";
    static final long DEFAULT_DEBOUNCE_MS = 300L;
    static final long DEFAULT_MIN_INTERVAL_MS = 1_000L;
    /**
     * 与 Paper ProfileProperty 的构造校验一致；超限的字段 agent 无法使用，不广播
     */
    static final int MAX_VALUE_CHARS = 32_767;
    static final int MAX_SIGNATURE_CHARS = 1_024;
    private static final String TEXTURES = "textures";

    private final SkinPropertiesService skinPropertiesService;
    private final SkinRefreshBroadcaster broadcaster;
    private final boolean enabled;
    private final long debounceMillis;
    private final long minIntervalMillis;
    private final Clock clock;
    private final Timer timer;
    private final ConcurrentHashMap<UUID, PlayerState> states = new ConcurrentHashMap<>();

    public SkinRefreshScheduler(@Inject SkinPropertiesService skinPropertiesService,
                                @Inject SkinRefreshBroadcaster broadcaster) {
        this(skinPropertiesService, broadcaster,
                Solon.cfg().getBool(ENABLED_KEY, false),
                nonNegative(Solon.cfg().getLong(DEBOUNCE_MS_KEY, DEFAULT_DEBOUNCE_MS), DEFAULT_DEBOUNCE_MS),
                nonNegative(Solon.cfg().getLong(MIN_INTERVAL_MS_KEY, DEFAULT_MIN_INTERVAL_MS),
                        DEFAULT_MIN_INTERVAL_MS),
                Clock.systemUTC(), executorTimer());
    }

    /**
     * 测试注入时钟与定时器
     */
    SkinRefreshScheduler(SkinPropertiesService skinPropertiesService, SkinRefreshBroadcaster broadcaster,
                         boolean enabled, long debounceMillis, long minIntervalMillis,
                         Clock clock, Timer timer) {
        this.skinPropertiesService = skinPropertiesService;
        this.broadcaster = broadcaster;
        this.enabled = enabled;
        this.debounceMillis = Math.max(0L, debounceMillis);
        this.minIntervalMillis = Math.max(0L, minIntervalMillis);
        this.clock = clock;
        this.timer = timer;
    }

    /**
     * 标记该玩家需要刷新；只在皮肤真正切换到不同条目并提交成功后调用
     */
    public void schedule(UUID mcUuid) {
        if (!enabled || mcUuid == null) return;
        try {
            long now = clock.millis();
            PlayerState state = states.computeIfAbsent(mcUuid, key -> new PlayerState());
            synchronized (state) {
                long generation = ++state.generation;
                cancel(state.future);
                long due = now + debounceMillis;
                if (state.lastBroadcastAt != Long.MIN_VALUE) {
                    due = Math.max(due, state.lastBroadcastAt + minIntervalMillis);
                }
                long delay = Math.max(0L, due - now);
                state.future = timer.schedule(() -> fire(mcUuid, state, generation), delay);
            }
        } catch (RuntimeException ignored) {
            // 刷新调度失败不得影响已经提交成功的换肤接口
        }
    }

    private void fire(UUID mcUuid, PlayerState state, long generation) {
        synchronized (state) {
            if (state.generation != generation) return;
        }

        GameProfile.Property texture = currentTexture(mcUuid);
        synchronized (state) {
            // 读取属性期间又有新切换：让新任务按防抖/间隔规则广播，本次旧任务不再发送
            if (state.generation != generation) return;
            state.future = null;
            if (texture == null) return;
            state.lastBroadcastAt = clock.millis();
        }
        broadcaster.broadcastSkinRefresh(mcUuid, texture.value(), texture.signature());
    }

    private GameProfile.Property currentTexture(UUID mcUuid) {
        List<GameProfile.Property> properties = skinPropertiesService.get(mcUuid);
        if (properties == null) return null;
        for (GameProfile.Property property : properties) {
            if (property == null || !TEXTURES.equals(property.name())) continue;
            if (valid(property.value(), MAX_VALUE_CHARS) && valid(property.signature(), MAX_SIGNATURE_CHARS))
                return property;
        }
        return null;
    }

    private static boolean valid(String text, int maxLength) {
        return text != null && !text.isBlank() && text.length() <= maxLength;
    }

    private static void cancel(Cancellable future) {
        if (future == null) return;
        try {
            future.cancel();
        } catch (RuntimeException ignored) {
            // 取消失败由任务代次校验兜底
        }
    }

    private static long nonNegative(long value, long fallback) {
        return value < 0L ? fallback : value;
    }

    private static Timer executorTimer() {
        var executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ALoginSkinRefresh");
            thread.setDaemon(true);
            return thread;
        });
        return (task, delayMillis) -> {
            ScheduledFuture<?> future = executor.schedule(task, delayMillis, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        };
    }

    interface Timer {
        Cancellable schedule(Runnable task, long delayMillis);
    }

    interface Cancellable {
        void cancel();
    }

    private static final class PlayerState {
        long generation;
        long lastBroadcastAt = Long.MIN_VALUE;
        Cancellable future;
    }
}
