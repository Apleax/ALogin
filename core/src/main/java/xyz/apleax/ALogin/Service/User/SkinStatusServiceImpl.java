package xyz.apleax.ALogin.Service.User;

import cn.dev33.satoken.stp.StpUtil;
import com.github.benmanes.caffeine.cache.Cache;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.VO.SkinStatusVO;

/**
 * 皮肤处理状态：上传后写入，异步处理期间更新，处理结束定格。
 * <p>
 * 状态只放内存（{@code SkinStatusCache}），不落库；重启后为 {@link SkinStatusVO#IDLE}。
 *
 * @author Apleax
 */
@Managed
@DamiTopic("user")
public class SkinStatusServiceImpl {
    private final Cache<@NotNull String, SkinStatusVO> statusCache;

    public SkinStatusServiceImpl(@Inject("SkinStatusCache") Cache<@NotNull String, SkinStatusVO> statusCache) {
        this.statusCache = statusCache;
    }

    /**
     * 当前登录账号的皮肤处理状态
     */
    public SkinStatusVO skinStatus() {
        String account = StpUtil.getLoginIdAsString();
        return statusOf(account);
    }

    /**
     * 指定账号的皮肤处理状态，没记录时返回 {@link SkinStatusVO#idle()}
     */
    public SkinStatusVO statusOf(String account) {
        SkinStatusVO status = account == null ? null : statusCache.getIfPresent(account);
        return status == null ? SkinStatusVO.idle() : status;
    }

    /**
     * 抢占一次上传：已有排队或处理中的任务时返回 {@code false}
     */
    public boolean tryBegin(String account) {
        if (account == null) return false;
        java.util.concurrent.atomic.AtomicBoolean won = new java.util.concurrent.atomic.AtomicBoolean(false);
        statusCache.asMap().compute(account, (key, current) -> {
            if (current != null && (SkinStatusVO.QUEUED.equals(current.status())
                    || SkinStatusVO.PROCESSING.equals(current.status()))) return current;
            won.set(true);
            return new SkinStatusVO(SkinStatusVO.QUEUED, null, null, System.currentTimeMillis(), null);
        });
        return won.get();
    }

    /**
     * 已提交到 MineSkin 队列
     */
    public void markQueued(String account) {
        put(account, SkinStatusVO.QUEUED, null, null, null);
    }

    /**
     * MineSkin 生成中，{@code eta} 为预计剩余毫秒
     */
    public void markProcessing(String account, Long eta) {
        put(account, SkinStatusVO.PROCESSING, eta, null, null);
    }

    /**
     * 皮肤已写入衣柜，{@code libraryId} 指向新条目
     */
    public void markSuccess(String account, Long libraryId) {
        put(account, SkinStatusVO.SUCCESS, null, null, libraryId == null ? null : String.valueOf(libraryId));
    }

    /**
     * 处理失败，{@code message} 是给用户看的原因
     */
    public void markFailed(String account, String message) {
        put(account, SkinStatusVO.FAILED, null, message, null);
    }

    private void put(String account, String status, Long eta, String message, String libraryId) {
        if (account == null) return;
        statusCache.put(account, new SkinStatusVO(status, eta, message, System.currentTimeMillis(), libraryId));
    }
}
