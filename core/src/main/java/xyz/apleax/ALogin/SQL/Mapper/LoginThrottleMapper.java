package xyz.apleax.ALogin.SQL.Mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import xyz.apleax.ALogin.PO.LoginThrottlePO;

/**
 * 登录限流行的持久层。
 * <p>
 * 这里所有写操作都是<b>单条带守卫的条件原子 UPDATE</b>，不从 Java 侧读旧值再覆盖写：
 * 登录限流会被同一账号/同一 IP 的并发请求同时命中，先查后写会丢计数、重复发信。
 * 语句只使用 MySQL 8 / SQL Server / H2(MySQL 模式) 都支持的通用子集（无 ON DUPLICATE KEY、无函数），
 * 因此 SQLite 等其它方言也不会因语法差异失效。
 *
 * @author Apleax
 */
@Mapper
public interface LoginThrottleMapper extends BaseMapper<LoginThrottlePO> {

    /**
     * 窗口内密码失败计数 +1；窗口已过期则从 1 重新计并把窗口起点挪到 now。
     * <p>
     * 赋值顺序（fail_count 先于 window_start）是刻意的：MySQL 的多列 UPDATE 按从左到右求值，
     * fail_count 的 CASE 读的是<b>旧</b> window_start；H2/SQL Server 则所有右值都按旧行求值。
     * 两种语义下结果一致。
     *
     * @return 1 = 命中行并累加；0 = 行不存在
     */
    @Update("""
            UPDATE login_throttle
               SET fail_count = CASE WHEN window_start + #{windowMillis} <= #{now} THEN 1 ELSE fail_count + 1 END,
                   window_start = CASE WHEN window_start + #{windowMillis} <= #{now} THEN #{now} ELSE window_start END,
                   updated_at = #{now}
             WHERE account = #{account}
            """)
    int incrementWindowFailure(@Param("account") String account,
                               @Param("now") long now,
                               @Param("windowMillis") long windowMillis);

    /**
     * 首次失败建行（fail_count = 1）。
     * 并发下同一账号只有一个线程能插入成功，其余线程会拿到主键冲突（SQLState 23xxx）后改走累加。
     */
    @Insert("""
            INSERT INTO login_throttle
                (account, window_start, fail_count, challenge_required, send_count,
                 with_code_fail_count, last_fail_ip, updated_at)
            VALUES (#{account}, #{now}, 1, FALSE, 0, 0, #{ip}, #{now})
            """)
    int insertFirstFailure(@Param("account") String account,
                           @Param("now") long now,
                           @Param("ip") String ip);

    /**
     * 置挑战态（幂等：已是挑战态时不重复写）
     */
    @Update("""
            UPDATE login_throttle
               SET challenge_required = TRUE, updated_at = #{now}
             WHERE account = #{account}
               AND challenge_required = FALSE
               AND (locked_until IS NULL OR locked_until <= #{now})
            """)
    int markChallengeRequired(@Param("account") String account, @Param("now") long now);

    /**
     * 窗口失败达到阈值后直接锁定（游戏端策略：不进入挑战态）。
     * 守卫 locked_until 保证并发下只有一次生效、锁定时间不被递增。
     */
    @Update("""
            UPDATE login_throttle
               SET locked_until = #{lockedUntil}, challenge_required = FALSE, updated_at = #{now}
             WHERE account = #{account}
               AND fail_count >= #{threshold}
               AND (locked_until IS NULL OR locked_until <= #{now})
            """)
    int lockAfterWindowFailures(@Param("account") String account,
                                @Param("now") long now,
                                @Param("lockedUntil") long lockedUntil,
                                @Param("threshold") int threshold);

    /**
     * 验证码通过后的密码失败计数 +1（仅宽限期内、未锁定、挑战态生效）
     */
    @Update("""
            UPDATE login_throttle
               SET with_code_fail_count = with_code_fail_count + 1, updated_at = #{now}
             WHERE account = #{account}
               AND challenge_required = TRUE
               AND verified_until > #{now}
               AND (locked_until IS NULL OR locked_until <= #{now})
            """)
    int incrementWithCodeFailure(@Param("account") String account, @Param("now") long now);

    /**
     * 验证码通过后连续密码失败达到阈值 → 锁定 10 分钟并清挑战态
     */
    @Update("""
            UPDATE login_throttle
               SET locked_until = #{lockedUntil}, challenge_required = FALSE, updated_at = #{now}
             WHERE account = #{account}
               AND with_code_fail_count >= #{threshold}
               AND (locked_until IS NULL OR locked_until <= #{now})
            """)
    int lockAfterChallengeFailures(@Param("account") String account,
                                   @Param("now") long now,
                                   @Param("lockedUntil") long lockedUntil,
                                   @Param("threshold") int threshold);

    /**
     * 验证码通过：写 10 分钟宽限，清零码后失败计数
     */
    @Update("""
            UPDATE login_throttle
               SET verified_until = #{verifiedUntil}, with_code_fail_count = 0, updated_at = #{now}
             WHERE account = #{account}
               AND challenge_required = TRUE
               AND (locked_until IS NULL OR locked_until <= #{now})
            """)
    int markChallengeVerified(@Param("account") String account,
                              @Param("now") long now,
                              @Param("verifiedUntil") long verifiedUntil);

    /**
     * 抢占一次发信窗口（发信单飞 + 60s 冷却 + 24h 日上限），全部在一个语句里完成：
     * <ul>
     *     <li>{@code challenge_sent_at} 守卫：冷却内抢不到 → 并发请求最多只有一个发得出去</li>
     *     <li>{@code send_count}/{@code send_window_start}：24h 窗口内累加，窗口过期重置为 1</li>
     * </ul>
     * 抢到（返回 1）的调用方才有资格发信；没抢到的按行内容区分冷却中 / 超日限。
     *
     * @return 1 = 抢占成功；0 = 冷却中、超日限或行不存在
     */
    @Update("""
            UPDATE login_throttle
               SET challenge_sent_at = #{now},
                   send_count = CASE WHEN send_window_start IS NULL OR send_window_start + #{windowMillis} <= #{now}
                                     THEN 1 ELSE send_count + 1 END,
                   send_window_start = CASE WHEN send_window_start IS NULL OR send_window_start + #{windowMillis} <= #{now}
                                     THEN #{now} ELSE send_window_start END,
                   updated_at = #{now}
             WHERE account = #{account}
               AND (challenge_sent_at IS NULL OR challenge_sent_at + #{cooldownMillis} <= #{now})
               AND (send_window_start IS NULL OR send_window_start + #{windowMillis} <= #{now}
                    OR send_count < #{dailyLimit})
            """)
    int claimChallengeSend(@Param("account") String account,
                           @Param("now") long now,
                           @Param("cooldownMillis") long cooldownMillis,
                           @Param("windowMillis") long windowMillis,
                           @Param("dailyLimit") int dailyLimit);

    /**
     * 发信提交失败时退还当日配额（冷却时间保留：发送失败后仍按 60s 冷却重发，不消耗日上限）
     *
     * @return 1 = 退还成功；0 = 抢占标记已被后续或前序请求覆盖
     */
    @Update("""
            UPDATE login_throttle
               SET send_count = CASE WHEN send_count > 0 THEN send_count - 1 ELSE 0 END,
                   updated_at = #{now}
             WHERE account = #{account} AND challenge_sent_at = #{claimedAt}
            """)
    int refundDailySend(@Param("account") String account,
                        @Param("now") long now,
                        @Param("claimedAt") long claimedAt);

    /**
     * 锁定到期后整行删除（含 fail_count，重新给 3 次机会）
     *
     * @return 1 = 删除了过期锁定行
     */
    @Delete("""
            DELETE FROM login_throttle
             WHERE account = #{account}
               AND locked_until IS NOT NULL
               AND locked_until <= #{now}
            """)
    int deleteExpiredLock(@Param("account") String account, @Param("now") long now);
}
