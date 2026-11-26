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
 * 状态只放内存（{@code SkinStatusCache}），不落库：它是一个短生命周期的进度条，
 * 重启后回到 {@link SkinStatusVO#IDLE} 是可接受的。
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
        SkinStatusVO status = account == null ? null : statusCache.getIfPresent(account);
        return status == null ? SkinStatusVO.idle() : status;
    }

    /**
     * 已提交到 MineSkin 队列
     */
    public void markQueued(String account) {
        put(account, SkinStatusVO.QUEUED, null, null);
    }

    /**
     * MineSkin 生成中，{@code eta} 为预计剩余毫秒
     */
    public void markProcessing(String account, Long eta) {
        put(account, SkinStatusVO.PROCESSING, eta, null);
    }

    /**
     * 皮肤已写库
     */
    public void markSuccess(String account) {
        put(account, SkinStatusVO.SUCCESS, null, null);
    }

    /**
     * 处理失败，{@code message} 是给用户看的原因
     */
    public void markFailed(String account, String message) {
        put(account, SkinStatusVO.FAILED, null, message);
    }

    private void put(String account, String status, Long eta, String message) {
        if (account == null) return;
        statusCache.put(account, new SkinStatusVO(status, eta, message, System.currentTimeMillis()));
    }
}
