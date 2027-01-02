package xyz.apleax.ALogin.Service.User;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.SkinLibraryPO;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.SQL.Service.ISkinLibraryService;
import xyz.apleax.ALogin.SQL.Service.ISkinService;
import xyz.apleax.ALogin.Service.Agent.SkinRefreshScheduler;
import xyz.apleax.ALogin.Util.AvatarCacheKeys;
import xyz.apleax.ALogin.Util.AvatarRenderer;
import xyz.apleax.ALogin.VO.SkinDownloadVO;
import xyz.apleax.ALogin.VO.SkinLibraryVO;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 皮肤衣柜：列表、切换、删除与预览
 *
 * @author Apleax
 */
@Managed
@DamiTopic("user")
public class SkinLibraryServiceImpl {
    /**
     * 衣柜上限（含正在使用的那一条）
     */
    public static final int LIBRARY_LIMIT = 5;
    /**
     * 按账号串行的锁分段数：同账号固定落同一把锁，账号再多也不会多占内存
     */
    private static final int ACCOUNT_LOCK_STRIPES = 64;
    private static final String PREVIEW_PATH = "/api/web/user/SkinAvatar";
    private static final String DOWNLOAD_PATH = "/api/web/user/SkinDownload";

    private final ISkinLibraryService skinLibraryService;
    private final ISkinService skinService;
    private final SkinPersistenceService skinPersistenceService;
    private final AvatarServiceImpl avatarService;
    private final AvatarDefaultProvider defaultProvider;
    private final SkinPropertiesService skinPropertiesService;
    private final SkinRefreshScheduler skinRefreshScheduler;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final Cache<@NotNull String, byte[]> renderCache;
    /**
     * 按账号串行化切换与删除，避免两者并发时删掉刚被设为在用的条目
     */
    private final ReentrantLock[] accountLocks = createAccountLocks();

    public SkinLibraryServiceImpl(@Ds("DataBase") ISkinLibraryService skinLibraryService,
                                  @Ds("DataBase") ISkinService skinService,
                                  @Inject SkinPersistenceService skinPersistenceService,
                                  @Inject AvatarServiceImpl avatarService,
                                  @Inject AvatarDefaultProvider defaultProvider,
                                  @Inject SkinPropertiesService skinPropertiesService,
                                  @Inject SkinRefreshScheduler skinRefreshScheduler,
                                  @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
                                  @Inject("AvatarRenderCache") Cache<@NotNull String, byte[]> renderCache) {
        this.skinLibraryService = skinLibraryService;
        this.skinService = skinService;
        this.skinPersistenceService = skinPersistenceService;
        this.avatarService = avatarService;
        this.defaultProvider = defaultProvider;
        this.skinPropertiesService = skinPropertiesService;
        this.skinRefreshScheduler = skinRefreshScheduler;
        this.accountCache = accountCache;
        this.renderCache = renderCache;
    }

    /**
     * 当前账号的衣柜
     */
    public SkinLibraryVO getSkinLibrary() {
        String account = currentAccount();
        List<SkinLibraryPO> rows = skinLibraryService.list(new LambdaQueryWrapper<SkinLibraryPO>()
                .select(SkinLibraryPO::getId, SkinLibraryPO::getSkinUuid, SkinLibraryPO::getCreatedAt)
                .eq(SkinLibraryPO::getAccount, account)
                .orderByAsc(SkinLibraryPO::getCreatedAt));
        UUID activeSkinUuid = activeSkinUuid(account);
        List<SkinLibraryVO.Item> items = new ArrayList<>(rows.size());
        String activeId = null;
        for (SkinLibraryPO row : rows) {
            boolean active = activeSkinUuid != null && activeSkinUuid.equals(row.getSkinUuid());
            if (active) activeId = String.valueOf(row.getId());
            items.add(new SkinLibraryVO.Item(String.valueOf(row.getId()), active, String.valueOf(row.getSkinUuid()),
                    row.getCreatedAt() == null ? 0L : row.getCreatedAt(),
                    PREVIEW_PATH + "?id=" + row.getId() + "&size=128",
                    DOWNLOAD_PATH + "?id=" + row.getId()));
        }
        return new SkinLibraryVO(LIBRARY_LIMIT, activeId, items);
    }

    /**
     * 把衣柜里的某一条设为当前使用的皮肤
     */
    public boolean useSkinLibraryItem(Long id) {
        String account = currentAccount();
        ReentrantLock lock = lockFor(account);
        lock.lock();
        try {
            // 先只取标识字段判断是否已在用，避免重复请求把原图/头像两张 BLOB 拉回来
            SkinLibraryPO selected = requireOwnedHeader(account, id);
            AccountPO accountPO = accountCache.get(account);
            if (accountPO == null || accountPO.getMcUuid() == null)
                throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
            UUID mcUuid = accountPO.getMcUuid();
            UUID activeSkinUuid = activeSkinUuid(account);
            if (activeSkinUuid != null && activeSkinUuid.equals(selected.getSkinUuid())) return true;

            SkinLibraryPO item = requireOwned(account, id);
            skinPersistenceService.writeSkin(mcUuid, item.getSkinUuid(),
                    item.getSkinImg(), item.getAvatar(), item.getProperties());
            skinPropertiesService.invalidate(mcUuid);
            avatarService.invalidate(mcUuid);
            skinRefreshScheduler.schedule(mcUuid);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 删除衣柜条目；正在使用的那条不允许删除
     */
    public boolean deleteSkinLibraryItem(Long id) {
        String account = currentAccount();
        ReentrantLock lock = lockFor(account);
        lock.lock();
        try {
            SkinLibraryPO item = requireOwned(account, id);
            UUID activeSkinUuid = activeSkinUuid(account);
            if (activeSkinUuid != null && activeSkinUuid.equals(item.getSkinUuid()))
                throw ApiException.of(ErrorCode.SKIN_LIBRARY_IN_USE);
            if (!skinLibraryService.removeById(id))
                throw ApiException.of(ErrorCode.SKIN_LIBRARY_NOT_FOUND);
            AvatarCacheKeys.invalidateLibrary(renderCache, id);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 取账号对应的锁
     */
    private ReentrantLock lockFor(String account) {
        return accountLocks[Math.floorMod(account.hashCode(), ACCOUNT_LOCK_STRIPES)];
    }

    private static ReentrantLock[] createAccountLocks() {
        ReentrantLock[] locks = new ReentrantLock[ACCOUNT_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) locks[i] = new ReentrantLock();
        return locks;
    }

    /**
     * 渲染衣柜条目的预览头像
     */
    public byte[] skinAvatarItem(Long id, int size, boolean overlay) {
        String account = currentAccount();
        int side = AvatarRenderer.clampSize(size);
        String cacheKey = AvatarCacheKeys.ofLibrary(account, id, side, overlay);
        byte[] cached = renderCache.getIfPresent(cacheKey);
        if (cached != null) return cached;

        SkinLibraryPO item = skinLibraryService.getOne(new LambdaQueryWrapper<SkinLibraryPO>()
                .select(SkinLibraryPO::getId, SkinLibraryPO::getAvatar, SkinLibraryPO::getSkinImg)
                .eq(SkinLibraryPO::getId, id)
                .eq(SkinLibraryPO::getAccount, account));
        if (item == null) throw ApiException.of(ErrorCode.SKIN_LIBRARY_NOT_FOUND);
        byte[] sheet = item.getAvatar() != null ? item.getAvatar()
                : AvatarRenderer.buildSheet(item.getSkinImg());
        byte[] png = AvatarRenderer.render(sheet, side, overlay);
        // 兜底图不进缓存，否则脏图会一直挂在条目上
        if (png == null) return defaultProvider.load(side);
        renderCache.put(cacheKey, png);
        return png;
    }

    /**
     * 下载衣柜条目的原始皮肤
     *
     * @param id 衣柜条目 id
     */
    public SkinDownloadVO skinDownloadItem(Long id) {
        String account = currentAccount();
        if (id == null) throw ApiException.of(ErrorCode.SKIN_LIBRARY_NOT_FOUND);
        SkinLibraryPO item = skinLibraryService.getOne(new LambdaQueryWrapper<SkinLibraryPO>()
                .select(SkinLibraryPO::getId, SkinLibraryPO::getSkinUuid,
                        SkinLibraryPO::getSkinImg, SkinLibraryPO::getVariant)
                .eq(SkinLibraryPO::getId, id)
                .eq(SkinLibraryPO::getAccount, account));
        if (item == null || item.getSkinImg() == null || item.getSkinImg().length == 0)
            throw ApiException.of(ErrorCode.SKIN_LIBRARY_NOT_FOUND);
        return new SkinDownloadVO(item.getSkinImg(), item.getVariant(),
                "skin-" + item.getSkinUuid() + ".png");
    }

    /**
     * 当前生效的皮肤 UUID；该账号还没有皮肤时返回 {@code null}
     */
    private UUID activeSkinUuid(String account) {
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null || accountPO.getMcUuid() == null) return null;
        SkinPO skin = skinService.getOne(new LambdaQueryWrapper<SkinPO>()
                .select(SkinPO::getSkinUuid)
                .eq(SkinPO::getMcUuid, accountPO.getMcUuid()));
        return skin == null ? null : skin.getSkinUuid();
    }

    /**
     * 取属于该账号的条目，不存在或不属于都按"无权限"处理
     */
    private SkinLibraryPO requireOwned(String account, Long id) {
        if (id == null) throw ApiException.of(ErrorCode.SKIN_LIBRARY_NOT_FOUND);
        SkinLibraryPO item = skinLibraryService.getOne(new LambdaQueryWrapper<SkinLibraryPO>()
                .eq(SkinLibraryPO::getId, id)
                .eq(SkinLibraryPO::getAccount, account));
        if (item == null) throw ApiException.of(ErrorCode.SKIN_LIBRARY_NOT_FOUND);
        return item;
    }

    /**
     * 取属于该账号的衣柜条目标识；只查 id 与 skin_uuid 用于判断是否已在用
     */
    private SkinLibraryPO requireOwnedHeader(String account, Long id) {
        if (id == null) throw ApiException.of(ErrorCode.SKIN_LIBRARY_NOT_FOUND);
        SkinLibraryPO item = skinLibraryService.getOne(new LambdaQueryWrapper<SkinLibraryPO>()
                .select(SkinLibraryPO::getId, SkinLibraryPO::getSkinUuid)
                .eq(SkinLibraryPO::getId, id)
                .eq(SkinLibraryPO::getAccount, account));
        if (item == null) throw ApiException.of(ErrorCode.SKIN_LIBRARY_NOT_FOUND);
        return item;
    }

    private static String currentAccount() {
        String account = StpUtil.getLoginIdAsString();
        if (account == null) throw ApiException.of(ErrorCode.NOT_LOGIN);
        return account;
    }
}
