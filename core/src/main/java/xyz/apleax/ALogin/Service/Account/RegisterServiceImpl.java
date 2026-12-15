package xyz.apleax.ALogin.Service.Account;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import org.noear.solon.data.annotation.Transaction;
import xyz.apleax.ALogin.BO.AccountBO;
import xyz.apleax.ALogin.ConvertMapper.BOtoPOConvert;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.LibreLoginPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;
import xyz.apleax.ALogin.SQL.Mapper.LibreLoginMapper;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.Util.Encrypt.EncryptorSelector;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;
import xyz.apleax.ALogin.Util.RandomStringUtils;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

import static xyz.apleax.ALogin.Util.VerifyCodeUtil.consumeVerifyCode;
import static xyz.apleax.ALogin.Util.VerifyCodeUtil.validateVerifyCode;

/**
 * 注册服务
 *
 * @author Apleax
 * @see RegisterServiceImpl#register(AccountBO, String, String)
 */
@Slf4j
@Managed
@DamiTopic("account")
public class RegisterServiceImpl {
    private static final int ACCOUNT_GEN_MAX_ATTEMPTS = 20;
    private static final String ALGORITHM_ARGON2 = "ARGON2";
    private static final DateTimeFormatter JOINED_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss[.SSS][.S]");

    private final IAccountService accountService;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache;
    private final PasswordEncryptor encryptor;
    private final EncryptorSelector selector;
    private final LibreLoginMapper libreLoginMapper;
    private final PepperService pepper;
    private final Argon2Gate argon2Gate;
    private final LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> verifyCodeCache;

    public RegisterServiceImpl(
            @Ds("DataBase") IAccountService accountService,
            @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
            @Inject("AccountIndexCache") LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache,
            @Inject("VerifyCode") LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> verifyCodeCache,
            @Inject("Algorithm") PasswordEncryptor encryptor,
            EncryptorSelector selector,
            @Ds("DataBase") LibreLoginMapper libreLoginMapper,
            PepperService pepper,
            Argon2Gate argon2Gate) {
        this.accountService = accountService;
        this.accountCache = accountCache;
        this.accountIndexCache = accountIndexCache;
        this.verifyCodeCache = verifyCodeCache;
        this.encryptor = encryptor;
        this.selector = selector;
        this.libreLoginMapper = libreLoginMapper;
        this.pepper = pepper;
        this.argon2Gate = argon2Gate;
    }

    /**
     * 注册：注册成功后返回账号
     * <p>
     * 红队 A#6（验证码两阶段）与 A#9（注册事务跨 Argon2）修复后的顺序：
     * 入参校验 → 验证码<b>只校验不消费</b> → pepper secret → Argon2（含闸门等待，此时尚未访问数据库）
     * → 查重/LibreLogin（事务从这里开始持有连接）→ 验证码<b>原子消费</b> → save。
     *
     * @param accountBO   账号信息
     * @param verify_code 验证码
     * @param real_ip     IP（仅用于日志，不写入 lastLoginIp）
     * @return 新账号 ID
     * @see AccountBO
     */
    @Transaction
    public String register(AccountBO accountBO, String verify_code, String real_ip) {
        if (accountBO == null) throw ApiException.of(ErrorCode.PARAM_MISSING);
        String email = accountBO.getEmail();
        if (email == null || email.isBlank()) throw ApiException.of(ErrorCode.EMAIL_EMPTY);
        if (accountBO.getPassword() == null || accountBO.getPassword().isEmpty())
            throw ApiException.of(ErrorCode.PASSWORD_EMPTY);

        VerifyCodeKey verifyCodeKey = new VerifyCodeKey(email, VerifyCodeType.REGISTER);
        // 两阶段消费第 1 步：只校验不消费（红队 A#6）——后续 429004/DB 冲突等失败不应把码吃掉
        if (validateVerifyCode(verifyCodeCache, verifyCodeKey, verify_code))
            throw ApiException.of(ErrorCode.VERIFY_CODE_INVALID);

        // 红队 A#7：pepper 启用时新密码必须用 Argon2（带 secret），不能沿用配置里的 SHA 系默认算法
        PasswordEncryptor hasher = selectHasher();

        // 新账号若启用 pepper：用 current secret 计算哈希并记录版本；关闭时保持 pepper_version=NULL
        int pepperVersion = -1;
        byte[] pepperSecret = null;
        if (pepper.enabled()) {
            int currentVersion = pepper.current();
            byte[] secret = pepper.secret(currentVersion);
            if (secret == null) {
                log.warn("pepper current 版本 {} 的 secret 缺失，本次注册不写 pepper，email={}", currentVersion, email);
            } else {
                pepperVersion = currentVersion;
                pepperSecret = secret;
            }
        }

        // 红队 A#9：Argon2（闸门排队最长 5s + 哈希约 300ms）必须在首次 DB 访问之前完成，
        // 否则 @Transaction 会从第一次查库起把连接持有到哈希结束。
        // 残留窗口：pepper.current()/secret() 在 180 天清理到期时会内部查一次 COUNT（见 PepperService），
        // 属低频管理动作，无法完全排除（已在交付报告标注）。
        String salt = RandomStringUtils.generateLowerUpper(32);
        String rawPassword = accountBO.getPassword();
        byte[] hashSecret = pepperSecret;
        String hashed = hashSecret == null
                ? argon2Gate.call(() -> hasher.encrypt(rawPassword, salt))
                : argon2Gate.call(() -> hasher.encrypt(rawPassword, salt, hashSecret));
        accountBO.setPassword(hashed);
        accountBO.setSalt(salt);
        accountBO.setAlgorithm(hasher.algorithmName());

        // ===== 以下才开始访问数据库（事务连接从第一次查库起持有） =====
        String existing = accountIndexCache.get(new AccountIndexCache(AccountType.EMAIL, email));
        if (existing != null) throw ApiException.of(ErrorCode.EMAIL_TAKEN);

        if (!populateIdentity(accountBO)) throw ApiException.of(ErrorCode.REGISTER_FAILED);
        AccountPO accountPO = BOtoPOConvert.INSTANCE.registerBOToAccountPO(accountBO);
        if (pepperVersion > 0) accountPO.setPepperVersion(pepperVersion);

        // 两阶段消费第 2 步：所有易失败步骤已过，save 前原子消费；并发双花/已用 → 404003 且不落库
        if (!consumeVerifyCode(verifyCodeCache, verifyCodeKey, verify_code)) {
            log.warn("注册验证码在提交前已被消费（并发或重复使用），email={}", email);
            throw ApiException.of(ErrorCode.VERIFY_CODE_INVALID);
        }

        try {
            if (!accountService.save(accountPO)) {
                log.warn("保存账号失败（未知原因），email={}, realIp={}", email, real_ip);
                throw ApiException.of(ErrorCode.REGISTER_FAILED);
            }
        } catch (Exception e) {
            if (isDuplicateKey(e)) {
                log.warn("注册冲突（UNIQUE 索引），email={}, msg={}", email, e.getMessage());
                throw ApiException.of(ErrorCode.EMAIL_TAKEN);
            }
            log.error("注册时发生未预期异常，email={}", email, e);
            throw e;  // 让事务回滚
        }

        String account = accountPO.getAccount();
        accountIndexCache.invalidate(new AccountIndexCache(AccountType.ACCOUNT, account));
        accountIndexCache.invalidate(new AccountIndexCache(AccountType.EMAIL, email));
        accountCache.invalidate(account);
        log.info("注册成功，account={}, email={}, mcUuid={}", account, email, accountBO.getMcUuid());
        return account;
    }

    /**
     * 红队 A#7：pepper 启用时新密码哈希固定使用 Argon2（三参会真正套用 secret）；
     * 未注册 Argon2 时按现有 {@code ALGORITHM_UNAVAILABLE} 语义失败，避免写出
     * “algorithm=SHA256 但 pepper_version=current” 的无效组合。
     */
    private PasswordEncryptor selectHasher() {
        if (!pepper.enabled()) return encryptor;
        PasswordEncryptor argon2 = selector.select(ALGORITHM_ARGON2);
        if (argon2 == null) {
            log.error("pepper 已启用但 Argon2 加密器未注册，拒绝写入新密码哈希");
            throw ApiException.of(ErrorCode.ALGORITHM_UNAVAILABLE);
        }
        return argon2;
    }

    /**
     * 生成唯一 account，并从 LibreLogin 迁移历史数据（会访问数据库）。
     * LibreLogin 表在全新部署中不存在，迁移失败不阻断注册。
     * <p>
     * 密码哈希已由 {@link #register(AccountBO, String, String)} 在本方法之前完成（红队 A#9）。
     *
     * @return 是否成功
     */
    private boolean populateIdentity(AccountBO accountBO) {
        String account = generateUniqueAccount();
        if (account == null) {
            log.warn("生成唯一账号失败，重试 {} 次后放弃", ACCOUNT_GEN_MAX_ATTEMPTS);
            return false;
        }
        accountBO.setAccount(account);

        List<LibreLoginPO> libreLoginPOS;
        try {
            libreLoginPOS = libreLoginMapper.selectList(
                    new LambdaQueryWrapper<LibreLoginPO>()
                            .select(LibreLoginPO::getUuid, LibreLoginPO::getJoined, LibreLoginPO::getLastNickname)
                            .eq(LibreLoginPO::getEmail, accountBO.getEmail())
                            .orderByAsc(LibreLoginPO::getJoined));
        } catch (RuntimeException e) {
            log.warn("查询 LibreLogin 数据失败，跳过迁移，email={}: {}", accountBO.getEmail(), e.getMessage());
            libreLoginPOS = List.of();
        }
        if (!libreLoginPOS.isEmpty()) {
            LibreLoginPO first = libreLoginPOS.getFirst();
            // LibreLogin 表中 joined 为 MySQL timestamp，转换为秒级时间戳
            accountBO.setRegistrationTime(parseJoinedTimestamp(first.getJoined()));
            accountBO.setMcUuid(first.getUuid());
            accountBO.setNickName(first.getLastNickname());
        } else {
            accountBO.setRegistrationTime(System.currentTimeMillis() / 1000);
            accountBO.setNickName(account);
            // 基于账号生成固定 UUID
            accountBO.setMcUuid(UUID.nameUUIDFromBytes(("Account:" + account)
                    .getBytes(StandardCharsets.UTF_8)));
        }
        return true;
    }

    /**
     * 生成一个 8 位数字、首位非 0、且在 数据库 中未被占用的账号。
     *
     * @return 生成的账号；重试次数用尽时返回 null
     */
    private String generateUniqueAccount() {
        for (int i = 0; i < ACCOUNT_GEN_MAX_ATTEMPTS; i++) {
            String candidate = RandomStringUtils.generateNum(8);
            // 首位为 0 会破坏账号格式一致性，跳过
            if (candidate.charAt(0) == '0') continue;
            // 已存在则跳过；并发情况下 DB UNIQUE 索引兜底
            if (accountService.exists(new LambdaQueryWrapper<AccountPO>()
                    .select(AccountPO::getAccount)
                    .eq(AccountPO::getAccount, candidate))) continue;
            return candidate;
        }
        return null;
    }

    /**
     * 判断异常链中是否包含 SQL 完整性约束冲突（SQLState 23xxx）
     */
    private static boolean isDuplicateKey(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause())
            if (c instanceof SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                if (state != null && state.startsWith("23")) return true;
            }
        return false;
    }

    /**
     * 将 LibreLogin 表中 MySQL timestamp 格式的时间字符串转换为秒级时间戳。
     *
     * @param joined joined 字段，形如 "yyyy-MM-dd HH:mm:ss"
     * @return 秒级时间戳，解析失败时返回当前时间戳
     */
    private Long parseJoinedTimestamp(String joined) {
        if (joined == null || joined.isBlank()) return System.currentTimeMillis() / 1000;
        try {
            return LocalDateTime.parse(joined, JOINED_FORMATTER)
                    .atZone(ZoneId.systemDefault())
                    .toInstant()
                    .getEpochSecond();
        } catch (DateTimeParseException e) {
            log.warn("Failed to parse LibreLogin joined time: {}", joined);
            return System.currentTimeMillis() / 1000;
        }
    }
}
