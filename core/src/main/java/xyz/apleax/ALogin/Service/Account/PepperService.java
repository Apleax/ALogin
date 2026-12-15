package xyz.apleax.ALogin.Service.Account;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.noear.solon.Solon;
import org.noear.solon.annotation.Managed;
import org.noear.solon.core.bean.LifecycleBean;
import org.noear.solon.core.util.ResourceUtil;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.Config.PepperProperties;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.PepperFile;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.Util.RandomStringUtils;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Pepper/key-version 服务（规格 §3.5）：文件加载与校验、{@code current/secret/isKnown}、
 * 30 天自动轮换、180 天保留、文件锁、原子写、启动期丢失保护。
 * <p>
 * 文件位置：{@code <运行目录>/<solon.app.name>/<Security.pepper.file>}（默认 {@code ./ALogin/peppers.json}），
 * 也接受绝对路径。文件内容为 {@link PepperFile}，secret 只存在文件里，绝不入库、绝不写日志。
 * <p>
 * 一致性约束：轮换/清理只在单实例内用 {@link #lock} 串行，并通过同目录 {@code peppers.json.lock}
 * 文件锁与其他实例串行；多实例必须共享同一个 peppers.json（部署文档标注）。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class PepperService implements LifecycleBean {
    /**
     * 30 天自动轮换
     */
    static final Duration ROTATE_INTERVAL = Duration.ofDays(30);
    /**
     * 180 天保留期（非 current 版本超期移除）
     */
    static final Duration RETENTION = Duration.ofDays(180);
    /**
     * 轮换检查最小间隔：60 秒内最多检查一次
     */
    static final long ROTATION_CHECK_INTERVAL_MS = 60_000L;
    /**
     * secret 长度：32 字节 = 64 位 hex
     */
    static final int SECRET_HEX_LENGTH = 64;
    private static final Pattern HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]+$");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PepperProperties properties;
    private final IAccountService accountService;
    /**
     * 以下三个字段仅测试构造用；生产为 null，改从 {@link PepperProperties} 读取
     */
    private final Boolean enabledOverride;
    private final Path fileOverride;
    private final AccountCounter counterOverride;

    /**
     * 串行化加载、轮换与清理（同 JVM）
     */
    private final Object lock = new Object();

    private volatile PepperFile data;
    private volatile boolean enabled;
    private volatile Path file;
    private volatile long lastCheckAt;
    private volatile boolean loaded;

    /**
     * 生产构造：配置来自 {@link PepperProperties} 的静态注入
     */
    public PepperService(PepperProperties properties, @Ds("DataBase") IAccountService accountService) {
        this.properties = properties;
        this.accountService = accountService;
        this.enabledOverride = null;
        this.fileOverride = null;
        this.counterOverride = null;
    }

    /**
     * 测试构造：显式指定开关、文件与账号计数（包内可见，不参与 Solon 装配）
     */
    PepperService(boolean enabled, Path file, AccountCounter counter) {
        this.properties = null;
        this.accountService = null;
        this.enabledOverride = enabled;
        this.fileOverride = file;
        this.counterOverride = counter;
    }

    /**
     * 启动期加载：坏文件 fail-fast；文件丢失且库中已有 pepper 账号则拒绝启动（规格 §8.2#7/#8/#11）。
     * <p>
     * 加载成功后立刻做一次轮换/保留检查（规格 §3.5「启动时 + 每次读取」）：内部沿用 60s 节流，
     * 写/读失败只记 ERROR 并继续使用旧 current，绝不把轮换失败升级成启动失败。
     */
    @Override
    public void start() {
        ensureLoaded();
        maybeRotateAndPrune();
        PepperFile snapshot = data;
        log.info("PepperService Loading Complete：enabled={}，file={}，current={}，versions={}",
                enabled, file, snapshot.current(), snapshot.versions().keySet());
    }

    /**
     * pepper 总开关
     */
    public boolean enabled() {
        ensureLoaded();
        return enabled;
    }

    /**
     * 当前生效版本号（读取时按 60 秒节流检查轮换与清理）
     */
    public int current() {
        ensureLoaded();
        maybeRotateAndPrune();
        return data.current();
    }

    /**
     * 版本是否仍被保留（决定 401014）
     */
    public boolean isKnown(int version) {
        ensureLoaded();
        maybeRotateAndPrune();
        return data.versions().containsKey(version);
    }

    /**
     * 取版本对应的 32 字节 secret；未知版本返回 null（调用方应先 {@link #isKnown(int)}）
     */
    public byte[] secret(int version) {
        ensureLoaded();
        maybeRotateAndPrune();
        PepperFile.PepperVersion versioned = data.versions().get(version);
        return versioned == null ? null : HexFormat.of().parseHex(versioned.secret());
    }

    /**
     * 当前生效版本对应的 secret
     */
    public byte[] currentSecret() {
        int version = current();
        return secret(version);
    }

    /**
     * peppers.json 的实际路径（日志/排障用）
     */
    public Path file() {
        ensureLoaded();
        return file;
    }

    /**
     * 懒加载：start() 与任何读取方法都会触发；失败后不会把 loaded 置真，便于启动直接失败
     */
    private void ensureLoaded() {
        if (loaded) return;
        synchronized (lock) {
            if (loaded) return;
            try {
                loadOrCreate();
            } catch (IOException e) {
                throw new IllegalStateException("pepper 文件加载失败：" + file, e);
            }
            loaded = true;
        }
    }

    private void loadOrCreate() throws IOException {
        if (properties != null) {
            enabled = properties.enabled();
            file = resolvePath(properties.file());
        } else {
            enabled = Boolean.TRUE.equals(enabledOverride);
            if (fileOverride == null) throw new IllegalStateException("pepper 测试构造缺少文件路径");
            file = fileOverride.toAbsolutePath().normalize();
        }
        // 文件锁内完成「读或建」，防止多实例同时启动各自建 v1
        withFileLock(() -> {
            PepperFile existing = readFileOrNull();
            if (existing != null) {
                data = existing;
                log.info("pepper 文件加载完成：{}，当前版本 {}，保留版本 {}", file, existing.current(),
                        existing.versions().keySet());
                return;
            }
            createFresh();
        });
    }

    /**
     * 文件缺失时的丢失保护 + 首次创建 v1（规格 §3.5 最后两条）
     */
    private void createFresh() throws IOException {
        long pepperAccounts = counter().countAll();
        if (pepperAccounts > 0) {
            throw new IllegalStateException("pepper 文件 " + file + " 不存在，但数据库已有 " + pepperAccounts
                    + " 个账号记录 pepper_version；为避免这些账号永久无法验证，已拒绝启动。"
                    + "请从备份恢复 peppers.json 后重启（若确认放弃这些账号，请先人工把 pepper_version 置 NULL）");
        }
        String secret = generateSecret();
        PepperFile created = new PepperFile(1,
                Map.of(1, new PepperFile.PepperVersion(secret, System.currentTimeMillis())));
        writeAtomically(created);
        data = created;
        log.warn("pepper 文件 {} 不存在且库中无 pepper 账号，已自动创建版本 1", file);
    }

    /**
     * 读取 JSON 并校验；文件不存在返回 null
     */
    private PepperFile readFileOrNull() throws IOException {
        if (!Files.exists(file)) return null;
        String json = Files.readString(file, StandardCharsets.UTF_8);
        PepperFile parsed;
        try {
            parsed = MAPPER.readValue(json, PepperFile.class);
        } catch (IOException e) {
            throw new IllegalStateException("pepper 文件解析失败（JSON 结构非法）：" + file, e);
        }
        validate(parsed);
        return parsed;
    }

    /**
     * 文件校验：current 必须存在、secret 为合法 hex 且 >= 32 字节、createdAt 合法；任何一项不合格都 fail-fast
     */
    static void validate(PepperFile parsed) {
        if (parsed == null) throw new IllegalStateException("pepper 文件内容为空");
        Map<Integer, PepperFile.PepperVersion> versions = parsed.versions();
        if (versions == null || versions.isEmpty()) {
            throw new IllegalStateException("pepper 文件缺少 versions");
        }
        if (!versions.containsKey(parsed.current())) {
            throw new IllegalStateException("pepper 文件的 current=" + parsed.current() + " 在 versions 中不存在");
        }
        for (Map.Entry<Integer, PepperFile.PepperVersion> entry : versions.entrySet()) {
            int version = entry.getKey();
            if (version <= 0) throw new IllegalStateException("pepper 版本号必须为正整数：" + version);
            PepperFile.PepperVersion versioned = entry.getValue();
            if (versioned == null) throw new IllegalStateException("pepper 版本 " + version + " 内容为空");
            String secret = versioned.secret();
            if (secret == null || secret.length() < SECRET_HEX_LENGTH || secret.length() % 2 != 0
                    || !HEX_PATTERN.matcher(secret).matches()) {
                throw new IllegalStateException(
                        "pepper 版本 " + version + " 的 secret 必须是至少 32 字节（64 位 hex）的合法 hex");
            }
            if (versioned.createdAt() <= 0) {
                throw new IllegalStateException("pepper 版本 " + version + " 的 createdAt 非法：" + versioned.createdAt());
            }
        }
    }

    /**
     * 读取路径上的轮换/清理检查：最多 60 秒一次。
     * <p>
     * 并发约定：{@code lastCheckAt} 是其他读者 fast path 的节流依据，必须在
     * {@code rotateAndPrune} 完成（成功刷新 {@code data}，或失败保持旧状态）之后才推进。
     * 基线实现曾在拿锁后、轮换完成前就写入 {@code lastCheckAt = now}，导致并发读者在 fast path
     * 看到"刚检查过"而直接 {@code return data.current()}，此时 {@code data} 仍是轮换前的旧版本
     * （PepperServiceTest.concurrentRotationChecksRotateOnlyOnce 读到 1）。把推进节流时间放到
     * finally 后，轮换期间的并发读者会进入 {@code lock} 等待，拿到锁后要么命中节流返回已刷新状态，
     * 要么由自己完成轮换，不再可能读到一次"已检查但未生效"的中间状态。
     */
    private void maybeRotateAndPrune() {
        if (!enabled) return;
        long now = System.currentTimeMillis();
        if (now - lastCheckAt < ROTATION_CHECK_INTERVAL_MS) return;
        synchronized (lock) {
            now = System.currentTimeMillis();
            if (now - lastCheckAt < ROTATION_CHECK_INTERVAL_MS) return;
            try {
                rotateAndPrune(now);
            } catch (Exception e) {
                // 写失败/读失败都继续用旧 current，下次重试（规格 §3.5）
                log.error("pepper 轮换/清理失败，继续使用当前版本 {}（下次重试）：{}", data.current(), e.toString());
            } finally {
                // 成功时 data 已在 rotateAndPrune 内刷新完毕；失败时同样推进节流（保留原 60s 重试语义）
                lastCheckAt = now;
            }
        }
    }

    /**
     * 30 天轮换 + 180 天保留清理（红队 A#3）：「读文件 → 校验 → 判定 → 写回」整体在同目录文件锁内完成
     * （多实例串行，避免重复轮换/互相覆盖），并始终把锁内读到的最新合法状态刷新进内存 {@code data}
     * （外部恢复/其他实例写入后，本实例下一次检查即可看到）。
     */
    private void rotateAndPrune(long now) throws IOException {
        withFileLock(() -> rotateAndPruneLocked(now));
    }

    private void rotateAndPruneLocked(long now) throws IOException {
        PepperFile latest = readFileOrNull();
        if (latest == null) {
            log.error("pepper 文件 {} 在运行期丢失，继续使用内存中的 current={}", file, data.current());
            return;
        }
        // 无论本次是否需要轮换/清理，都先把锁内读到的最新合法状态刷新进内存（红队 A#3）
        data = latest;
        PepperFile.PepperVersion currentVersion = latest.versions().get(latest.current());
        Map<Integer, PepperFile.PepperVersion> next = new TreeMap<>(latest.versions());
        int current = latest.current();
        boolean changed = false;

        if (now - currentVersion.createdAt() >= ROTATE_INTERVAL.toMillis()) {
            int nextVersion = next.keySet().stream().mapToInt(Integer::intValue).max().orElse(0) + 1;
            next.put(nextVersion, new PepperFile.PepperVersion(generateSecret(), now));
            current = nextVersion;
            changed = true;
            log.info("pepper 已自动轮换：版本 {} → {}（当前版本已满 30 天）", latest.current(), nextVersion);
        }

        // 保留期清理：非 current 且超过 180 天；移除前统计使用该版本的账号数并写日志
        List<Integer> expired = new ArrayList<>();
        for (Map.Entry<Integer, PepperFile.PepperVersion> entry : next.entrySet()) {
            if (entry.getKey() == current) continue;
            if (now - entry.getValue().createdAt() > RETENTION.toMillis()) expired.add(entry.getKey());
        }
        for (int version : expired) {
            long affected = counter().countByVersion(version);
            if (affected > 0) {
                log.warn("移除过期 pepper 版本 {}（超过 180 天）：{} 个使用该版本的账号将被要求重置密码", version, affected);
            } else {
                log.info("移除过期 pepper 版本 {}（超过 180 天）：无账号使用", version);
            }
            next.remove(version);
            changed = true;
        }

        if (!changed) return;
        PepperFile updated = new PepperFile(current, Collections.unmodifiableMap(next));
        writeAtomically(updated);
        data = updated;
        log.info("pepper 文件已更新：{}，current={}，保留版本 {}", file, updated.current(), updated.versions().keySet());
    }

    /**
     * 原子写：同目录临时文件 + fsync + ATOMIC_MOVE（POSIX 0600；Windows 无 POSIX 权限，尽力而为）
     */
    private void writeAtomically(PepperFile content) throws IOException {
        Path target = file.toAbsolutePath().normalize();
        Path dir = target.getParent();
        if (dir == null) throw new IllegalStateException("pepper 文件路径没有父目录：" + target);
        Files.createDirectories(dir);
        byte[] bytes = (MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(content)
                + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
        Path temp = Files.createTempFile(dir, "peppers-", ".json.tmp");
        try {
            restrictPermissions(temp);
            try (FileChannel channel = FileChannel.open(temp,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                log.warn("文件系统不支持 ATOMIC_MOVE，退化为普通改名：{}", target);
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * 尽量收紧文件权限：POSIX 系统 0600；Windows 没有 POSIX 视图，退化为依赖目录 ACL
     */
    private static void restrictPermissions(Path path) {
        try {
            Set<String> views = FileSystems.getDefault().supportedFileAttributeViews();
            if (views.contains("posix")) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
            } else {
                log.debug("当前文件系统不支持 POSIX 权限视图（Windows），pepper 文件 0600 由目录 ACL 兜底：{}", path);
            }
        } catch (UnsupportedOperationException | IOException e) {
            log.warn("设置 pepper 文件权限失败（继续）：{}，原因={}", path, e.toString());
        }
    }

    /**
     * 同目录 {@code peppers.json.lock} 文件锁：多实例串行（同 JVM 先由 {@link #lock} 串行）
     */
    private void withFileLock(IoAction action) throws IOException {
        Path lockFile = file.resolveSibling(file.getFileName() + ".lock");
        Files.createDirectories(lockFile.toAbsolutePath().normalize().getParent());
        try (FileChannel channel = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock fileLock = channel.lock();
            try {
                action.run();
            } finally {
                fileLock.release();
            }
        }
    }

    /**
     * 解析 pepper 文件路径：绝对路径原样使用；相对路径按 {@code ./<appName>/<file>} 解析，
     * 与 {@code AvatarDefaultProvider}/{@code MailUtil} 的外部文件约定一致
     */
    static Path resolvePath(String fileName) {
        Path configured = Path.of(fileName);
        if (configured.isAbsolute()) return configured.normalize();
        String appName = Solon.cfg().appName();
        if (appName == null || appName.isBlank()) appName = "ALogin";
        String relative = appName + File.separator + fileName;
        URL external = ResourceUtil.getResourceByFile("./" + relative);
        if (external != null) {
            try {
                return Path.of(external.toURI()).toAbsolutePath().normalize();
            } catch (Exception e) {
                log.warn("解析 pepper 文件路径失败，回退运行目录相对路径：{}，原因={}", relative, e.toString());
            }
        }
        return Path.of(relative).toAbsolutePath().normalize();
    }

    private static String generateSecret() {
        return RandomStringUtils.generateHex(SECRET_HEX_LENGTH);
    }

    private AccountCounter counter() {
        if (counterOverride != null) return counterOverride;
        if (accountService == null) throw new IllegalStateException("PepperService 缺少账号计数依赖");
        return new ServiceAccountCounter(accountService);
    }

    /**
     * 账号计数探针：启动期丢失保护与保留清理都要查库，抽出来便于单测
     */
    interface AccountCounter {
        /**
         * {@code pepper_version IS NOT NULL} 的账号数
         */
        long countAll();

        /**
         * 使用指定 pepper 版本的账号数
         */
        long countByVersion(int version);
    }

    @FunctionalInterface
    interface IoAction {
        void run() throws IOException;
    }

    private record ServiceAccountCounter(IAccountService accountService) implements AccountCounter {
        @Override
        public long countAll() {
            return accountService.count(new LambdaQueryWrapper<AccountPO>()
                    .isNotNull(AccountPO::getPepperVersion));
        }

        @Override
        public long countByVersion(int version) {
            return accountService.count(new LambdaQueryWrapper<AccountPO>()
                    .eq(AccountPO::getPepperVersion, version));
        }
    }
}
