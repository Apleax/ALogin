package xyz.apleax.ALogin.Service.User;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.mineskin.MineSkinClient;
import org.mineskin.data.CodeAndMessage;
import org.mineskin.data.JobInfo;
import org.mineskin.data.JobStatus;
import org.mineskin.data.SkinInfo;
import org.mineskin.data.Variant;
import org.mineskin.data.Visibility;
import org.mineskin.exception.MineSkinRequestException;
import org.mineskin.request.GenerateRequest;
import org.mineskin.response.JobResponse;
import org.mineskin.response.MineSkinResponse;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.core.bean.LifecycleBean;
import org.noear.solon.core.handle.UploadedFile;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.SkinLibraryPO;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.SQL.Service.ISkinLibraryService;
import xyz.apleax.ALogin.SQL.Service.ISkinService;
import xyz.apleax.ALogin.Util.AvatarRenderer;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;

/**
 * 皮肤上传：同步阶段只做校验，通过后写入衣柜的活交给异步线程
 *
 * @author Apleax
 */
@Slf4j
@Managed
@DamiTopic("user")
public class UploadSkinServiceImpl implements LifecycleBean {
    private static final int MOJANG_BROKEN_UUID_LENGTH = 32;
    /**
     * 皮肤文件最大字节数：200 KB
     */
    private static final int MAX_SKIN_FILE_SIZE = 200 * 1024;
    /**
     * Minecraft 官方皮肤宽度
     */
    private static final int SKIN_WIDTH = 64;
    /**
     * Minecraft 官方皮肤高度
     */
    private static final int SKIN_HEIGHT_MODERN = 64;
    /**
     * 等待 MineSkin 处理完成的超时时间（秒）
     */
    private static final long MINESKIN_TIMEOUT_SECONDS = 30L;
    /**
     * 轮询 MineSkin 任务状态的间隔（毫秒）
     */
    private static final long MINESKIN_POLL_INTERVAL_MS = 500L;
    /**
     * MineSkin 请求失败的最大尝试次数（含首次）
     */
    private static final int MINESKIN_MAX_ATTEMPTS = 3;
    /**
     * 写库死锁的最大尝试次数（含首次）
     */
    private static final int DB_MAX_ATTEMPTS = 3;
    /**
     * 皮肤类型：宽体
     */
    private static final String VARIANT_CLASSIC = "CLASSIC";
    /**
     * 皮肤类型：纤细
     */
    private static final String VARIANT_SLIM = "SLIM";

    /**
     * 皮肤异步处理执行器：每任务分配一虚拟线程
     */
    private final ExecutorService skinExecutor = Executors.newVirtualThreadPerTaskExecutor();

    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final MineSkinClient skinsClient;
    private final SkinPersistenceService skinPersistenceService;
    private final SkinPropertiesService skinPropertiesService;
    private final SkinStatusServiceImpl skinStatusService;
    private final AvatarServiceImpl avatarService;
    private final ISkinLibraryService skinLibraryService;
    private final ISkinService skinService;

    public UploadSkinServiceImpl(
            @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
            @Inject MineSkinClient skinsClient,
            @Inject SkinPersistenceService skinPersistenceService,
            @Inject SkinPropertiesService skinPropertiesService,
            @Inject SkinStatusServiceImpl skinStatusService,
            @Inject AvatarServiceImpl avatarService,
            @Inject ISkinLibraryService skinLibraryService,
            @Inject ISkinService skinService) {
        this.accountCache = accountCache;
        this.skinsClient = skinsClient;
        this.skinPersistenceService = skinPersistenceService;
        this.skinPropertiesService = skinPropertiesService;
        this.skinStatusService = skinStatusService;
        this.avatarService = avatarService;
        this.skinLibraryService = skinLibraryService;
        this.skinService = skinService;
    }

    @Override
    public void stop() {
        skinExecutor.shutdownNow();
    }

    /**
     * 上传皮肤到衣柜：同步只做校验与查重，通过后立即返回，MineSkin 处理与入库转异步
     */
    public boolean uploadSkin(UploadedFile skin, String variant) throws IOException {
        String extension = skin.getExtension();
        if (extension == null || !extension.equalsIgnoreCase("png"))
            throw ApiException.of(ErrorCode.SKIN_TYPE_UNSUPPORTED);

        String normalizedVariant = normalizeVariant(variant);
        if (!VARIANT_CLASSIC.equals(normalizedVariant) && !VARIANT_SLIM.equals(normalizedVariant)) {
            skin.delete();
            log.warn("皮肤类型非法，variant={}", variant);
            throw ApiException.of(ErrorCode.SKIN_REQUEST_INVALID);
        }

        String account = StpUtil.getLoginIdAsString();
        if (account == null) throw ApiException.of(ErrorCode.NOT_LOGIN);
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);

        if (skin.getContentSize() > MAX_SKIN_FILE_SIZE) {
            log.warn("皮肤文件超过大小上限，用户: {}，size={} bytes", account, skin.getContentSize());
            skin.delete();
            throw ApiException.of(ErrorCode.SKIN_TOO_LARGE);
        }

        byte[] skinData;
        try {
            skinData = skin.getContentAsBytes();
        } finally {
            skin.delete();
        }
        if (skinData == null || skinData.length == 0) {
            log.warn("皮肤文件为空，用户: {}", account);
            throw ApiException.of(ErrorCode.SKIN_EMPTY);
        }
        if (skinData.length > MAX_SKIN_FILE_SIZE) {
            log.warn("皮肤文件超过大小上限，用户: {}，size={} bytes", account, skinData.length);
            throw ApiException.of(ErrorCode.SKIN_TOO_LARGE);
        }
        // 契约（UNV-07）：只接受可完整解码的 PNG；改名 GIF/JPEG/BMP、截断 PNG 一律在此拒绝。
        // 完整解码（而非只读文件头）才能保证 PNG 结构合法、IDAT 数据完整。
        BufferedImage skinImage = decodeSkinPng(skinData);
        if (skinImage == null) {
            log.warn("皮肤文件不是可完整解码的 PNG 图片，用户: {}", account);
            throw ApiException.of(ErrorCode.SKIN_TYPE_UNSUPPORTED);
        }
        if (!isSkinDimensionValid(skinImage)) {
            log.warn("皮肤尺寸不合法，用户: {}，实际: {}x{}", account, skinImage.getWidth(), skinImage.getHeight());
            throw ApiException.of(ErrorCode.SKIN_DIMENSION_INVALID);
        }

        // 契约变化：此前 skinData 为上传原始字节，查重 hash / 入库 / MineSkin 出站均原样转发；
        // 自本版本起，此处将 skinData 替换为「解码后重编码的规范 PNG」净化字节（像素无损、RGBA 原样），
        // polyglot 尾缀与无关 chunk 随重编码丢弃，后续全部步骤只消费净化字节。
        skinData = encodeSkinPng(skinImage);
        if (skinData == null) {
            // 防御分支：有 PNG reader 必有 writer，正常不可达
            log.warn("皮肤图片重编码为规范 PNG 失败，用户: {}", account);
            throw ApiException.of(ErrorCode.SKIN_TYPE_UNSUPPORTED);
        }

        // 一次取出该账号已有的条目（最多 5 条），同时完成查重与容量判断
        String fileHash = sha256Hex(skinData);
        List<SkinLibraryPO> existing = skinLibraryService.list(new LambdaQueryWrapper<SkinLibraryPO>()
                .select(SkinLibraryPO::getId, SkinLibraryPO::getFileHash)
                .eq(SkinLibraryPO::getAccount, account));
        for (SkinLibraryPO row : existing)
            if (fileHash.equalsIgnoreCase(row.getFileHash()))
                throw ApiException.of(ErrorCode.SKIN_LIBRARY_DUPLICATE);
        if (existing.size() >= SkinLibraryServiceImpl.LIBRARY_LIMIT)
            throw ApiException.of(ErrorCode.SKIN_LIBRARY_FULL);
        if (!skinStatusService.tryBegin(account))
            throw ApiException.of(ErrorCode.SKIN_UPLOAD_IN_PROGRESS);

        try {
            processSkinAsync(account, accountPO.getMcUuid(), accountPO.getNickName(),
                    normalizedVariant, fileHash, skinData);
        } catch (RuntimeException e) {
            // 提交失败要把抢占标记复位，否则账号会被 409009 锁住
            skinStatusService.markFailed(account, "服务器繁忙，请稍后重试");
            throw e;
        }
        return true;
    }

    /**
     * 异步处理：MineSkin 生成并签名 → 写入衣柜（首次上传同时应用）→ 失效缓存
     */
    private void processSkinAsync(String account, UUID mcUuid, String nickName, String variant,
                                  String fileHash, byte[] skinData) {
        skinExecutor.submit(() -> {
            try {
                SkinInfo skinInfo = submitToMineSkin(account, nickName, variant, skinData);

                UUID skinUuid;
                try {
                    skinUuid = parseMojangUuid(skinInfo.uuid());
                } catch (IllegalArgumentException e) {
                    throw new SkinProcessException("皮肤数据处理失败，请重试", e);
                }

                List<GameProfile.Property> properties = Collections.singletonList(new GameProfile.Property(
                        "textures",
                        skinInfo.texture().data().value(),
                        skinInfo.texture().data().signature()));

                // 头像贴图在事务外生成：纯 CPU 操作；生成失败不阻断保存（avatar 置空，读路径会现场生成）
                byte[] avatarSheet = AvatarRenderer.buildSheet(skinData);
                boolean firstUpload = !skinService.exists(new LambdaQueryWrapper<SkinPO>()
                        .eq(SkinPO::getMcUuid, mcUuid));
                long libraryId = writeLibraryWithRetry(account, mcUuid, skinUuid, fileHash,
                        variant, skinData, avatarSheet, properties, firstUpload);

                // 只有首次上传会自动应用，此时相当于一次切换，才需要刷新头像与皮肤属性缓存
                if (firstUpload) {
                    avatarService.invalidate(mcUuid);
                    skinPropertiesService.invalidate(mcUuid);
                }
                skinStatusService.markSuccess(account, libraryId);
                log.debug("皮肤已加入衣柜，用户: {}，条目: {}，首次应用: {}", account, libraryId, firstUpload);
            } catch (SkinProcessException e) {
                log.warn("皮肤处理失败，用户: {}，原因: {}", account, e.getMessage());
                skinStatusService.markFailed(account, e.userMessage);
            } catch (Exception e) {
                log.error("皮肤异步处理异常，用户: {}", account, e);
                skinStatusService.markFailed(account, "服务器处理异常，请稍后重试或联系管理员");
            }
        });
    }

    /**
     * 提交 MineSkin 并等待完成：网络类失败（超时/IO）自动重试，业务类失败（图片被拒）不重试。
     *
     * @param account  用户账号
     * @param nickName 玩家昵称
     * @param variant  皮肤类型（已归一化的 CLASSIC / SLIM）
     * @param skinData 皮肤图片字节数组
     */
    private SkinInfo submitToMineSkin(String account, String nickName, String variant, byte[] skinData) {
        int attempt = 0;
        // 同步阶段已校验并归一化，这里只做枚举映射
        Variant playerVariant = VARIANT_SLIM.equals(variant) ? Variant.SLIM : Variant.CLASSIC;
        while (true) {
            attempt++;
            try {
                GenerateRequest request = GenerateRequest.upload(new ByteArrayInputStream(skinData))
                        .name(nickName)
                        .variant(playerVariant)
                        .visibility(Visibility.PUBLIC);
                // 自己拿 jobId 轮询而不是 waitForCompletion：后者内部轮询且无回调，
                // 拿不到中间状态，前端就只能盲等
                JobInfo job = skinsClient.queue().submit(request)
                        .get(MINESKIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .getJob();
                skinStatusService.markQueued(account);
                return awaitSkinReady(account, job);
            } catch (TimeoutException e) {
                if (attempt >= MINESKIN_MAX_ATTEMPTS) throw new SkinProcessException("皮肤处理超时，请稍后重试", e);
                log.warn("MineSkin 处理超时，重试 {}/{}，用户: {}", attempt, MINESKIN_MAX_ATTEMPTS, account);
                sleepBeforeRetry(attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SkinProcessException("皮肤处理被中断", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (!isNetworkError(cause) || attempt >= MINESKIN_MAX_ATTEMPTS) {
                    logMineSkinError(cause);
                    throw new SkinProcessException("皮肤处理失败，请确认图片符合要求后重试", e);
                }
                log.warn("MineSkin 网络异常，重试 {}/{}，用户: {}，原因: {}",
                        attempt, MINESKIN_MAX_ATTEMPTS, account, cause == null ? "unknown" : cause.getMessage());
                sleepBeforeRetry(attempt);
            }
        }
    }

    /**
     * 轮询 MineSkin 任务直到出结果，每轮同步一次皮肤状态。
     */
    private SkinInfo awaitSkinReady(String account, JobInfo job) throws ExecutionException, InterruptedException, TimeoutException {
        String jobId = job.id();
        long deadline = System.currentTimeMillis() + MINESKIN_TIMEOUT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            JobResponse response = skinsClient.queue().get(jobId)
                    .get(MINESKIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            JobInfo current = response.getJob();
            JobStatus status = current.status();
            if (status == JobStatus.FAILED || status == JobStatus.UNKNOWN)
                throw new SkinProcessException("皮肤处理失败，请确认图片符合要求后重试", null);
            if (status == JobStatus.COMPLETED || status.isDone())
                return response.getOrLoadSkin(skinsClient).get(MINESKIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            skinStatusService.markProcessing(account, current.eta() > 0 ? current.eta() : null);
            Thread.sleep(MINESKIN_POLL_INTERVAL_MS);
        }
        throw new TimeoutException("等待 MineSkin 处理超时");
    }

    /**
     * 写衣柜：撞唯一键说明同账号已有同文件或同纹理，转成用户可读的失败原因
     */
    private long writeLibraryWithRetry(String account, UUID mcUuid, UUID skinUuid, String fileHash, String variant,
                                       byte[] skinData, byte[] avatarSheet,
                                       List<GameProfile.Property> properties, boolean applyNow) {
        int attempt = 0;
        while (true) {
            attempt++;
            try {
                return skinPersistenceService.addLibraryItem(account, mcUuid, skinUuid, fileHash, variant,
                        skinData, avatarSheet, properties, applyNow);
            } catch (RuntimeException e) {
                if (SkinPersistenceService.isDuplicateKey(e))
                    throw new SkinProcessException("该皮肤已在衣柜中", e);
                if (!isDeadlock(e) || attempt >= DB_MAX_ATTEMPTS) throw e;
                log.warn("衣柜写库死锁，重试 {}/{}，用户: {}", attempt, DB_MAX_ATTEMPTS, account);
                sleepBeforeRetry(attempt);
            }
        }
    }

    /**
     * 用 PNG ImageReader 完整解码皮肤字节（UNV-07）。
     * <p>
     * 与旧实现只读文件头不同，这里执行 {@code read(0)} 完整解码：
     * 改名 GIF/JPEG/BMP（非 PNG 签名）、截断 PNG（IHDR 后无 IDAT / IDAT 数据不足）、
     * 纯文本等无法完整解码的输入一律返回 null。
     * polyglot（合法 PNG + 尾缀 zip/html 等）能完整解码，尾缀在后续重编码时被丢弃。
     *
     * @param skinData 上传的原始字节
     * @return 解码后的图片；不可解析/截断时返回 null
     */
    static BufferedImage decodeSkinPng(byte[] skinData) {
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(skinData))) {
            if (iis == null) return null;
            // 显式取 PNG reader：不按字节签名嗅探格式，改名样本在此拒绝
            Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("png");
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                return reader.read(0); // 完整解码；损坏/截断在此抛异常
            } catch (IOException | RuntimeException e) {
                log.warn("皮肤图片 PNG 解码失败: {}", e.toString());
                return null;
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            log.warn("皮肤图片输入流异常: {}", e.toString());
            return null;
        }
    }

    /**
     * 皮肤尺寸必须为 Minecraft 官方 64x64（64x32 旧皮肤不支持）
     */
    static boolean isSkinDimensionValid(BufferedImage image) {
        return image.getWidth() == SKIN_WIDTH && image.getHeight() == SKIN_HEIGHT_MODERN;
    }

    /**
     * 把解码后的图片重编码为规范 PNG。
     * 不做颜色空间转换、不重新绘制：读出的 BufferedImage 原样写出，RGBA/透明像素保持无损。
     *
     * @param image 已通过完整解码的图片
     * @return 规范 PNG 字节；无 PNG writer 或写出异常时返回 null
     */
    static byte[] encodeSkinPng(BufferedImage image) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(image, "png", out)) {
                log.warn("皮肤图片 PNG 编码失败：无可用 PNG writer");
                return null;
            }
            return out.toByteArray();
        } catch (IOException e) {
            log.warn("皮肤图片 PNG 编码失败: {}", e.toString());
            return null;
        }
    }

    /**
     * 文件字节的 SHA-256 十六进制，用于同账号查重
     */
    private static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /**
     * 皮肤类型归一化：去空白并转大写，{@code null} 原样返回
     */
    private static String normalizeVariant(String variant) {
        return variant == null ? null : variant.trim().toUpperCase(Locale.ROOT);
    }

    private static void logMineSkinError(Throwable throwable) {
        if (throwable instanceof CompletionException completionException && completionException.getCause() != null)
            throwable = completionException.getCause();
        if (throwable instanceof MineSkinRequestException requestException) {
            MineSkinResponse<?> response = requestException.getResponse();
            Optional<CodeAndMessage> detailsOptional = response.getErrorOrMessage();
            detailsOptional.ifPresent(details ->
                    log.error("MineSkin 错误 {}: {}", details.code(), details.message()));
            return;
        }
        log.error("UploadSkinError", throwable);
    }

    private static boolean isNetworkError(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            // MineSkin 明确返回的业务错误（如图片不合规）不可重试
            if (c instanceof MineSkinRequestException) return false;
            // 连接/读取失败等 IO 异常（含 SocketTimeout/Connect/UnknownHost）视为网络问题，可重试
            if (c instanceof IOException) return true;
        }
        return false;
    }

    private static boolean isDeadlock(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                if (state != null && state.startsWith("40")) return true;
                if (sqlEx.getErrorCode() == 1213) return true;
            }
            String msg = c.getMessage();
            if (msg != null && msg.contains("Deadlock found")) return true;
        }
        return false;
    }

    private static void sleepBeforeRetry(int attempt) {
        try {
            Thread.sleep(200L * attempt);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static UUID parseMojangUuid(String uuidString) {
        if (uuidString == null || uuidString.isEmpty())
            throw new IllegalArgumentException("UUID string cannot be null or empty");

        if (uuidString.contains("-")) return UUID.fromString(uuidString);

        if (uuidString.length() != MOJANG_BROKEN_UUID_LENGTH)
            throw new IllegalArgumentException("Invalid UUID string length: " + uuidString.length());

        String formattedUuid = String.format("%s-%s-%s-%s-%s",
                uuidString.substring(0, 8),
                uuidString.substring(8, 12),
                uuidString.substring(12, 16),
                uuidString.substring(16, 20),
                uuidString.substring(20, 32));

        return UUID.fromString(formattedUuid);
    }

    private static class SkinProcessException extends RuntimeException {
        final String userMessage;

        SkinProcessException(String userMessage, Throwable cause) {
            super(userMessage, cause);
            this.userMessage = userMessage;
        }
    }
}
