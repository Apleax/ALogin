package xyz.apleax.ALogin.Service.Account;

import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import lombok.extern.slf4j.Slf4j;
import org.noear.dami2.Dami;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;

import java.util.HashMap;
import java.util.Map;

/**
 * 密码登录（含动态码校验通过后的第二步）共用的会话完成逻辑：
 * 写登录态 → 签发对应设备键的 AToken → 记录 loginMethod → 派发一次进服放行事件。
 * 调用方必须已完成所有认证校验，且处于可用的 Sa-Token 上下文。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class LoginSessionCompleter {
    private final AccountLoginStateService loginStateService;

    public LoginSessionCompleter(AccountLoginStateService loginStateService) {
        this.loginStateService = loginStateService;
    }

    public SaTokenInfo completePasswordLogin(String account, AccountType accountType, LoginDevice device,
                                             boolean internalProxy, String realIp, String gameToken,
                                             boolean failOnPersistFailure) {
        long now = System.currentTimeMillis();
        if (internalProxy) {
            try {
                if (!loginStateService.recordLoginWithoutIp(account, now)) {
                    log.warn("更新最后登录时间未命中账号，account={}", account);
                }
            } catch (RuntimeException e) {
                log.warn("更新最后登录时间失败，account={}: {}", account, e.toString());
            }
        } else {
            boolean updated = loginStateService.recordLogin(account, realIp, now);
            if (!updated) {
                if (failOnPersistFailure) {
                    log.error("更新最后登录 IP 失败，拒绝登录，account={}", account);
                    throw ApiException.of(ErrorCode.LOGIN_PERSIST_FAILED);
                }
                log.debug("最后登录 IP 或登录时间更新失败，account={}", account);
            }
        }

        if (device == LoginDevice.GAME) {
            GameATokenPolicy.login(account);
        } else {
            StpUtil.login(account, device.getKey());
        }
        StpUtil.getTokenSession().set("loginMethod", accountType.getKey());
        SaTokenInfo tokenInfo = StpUtil.getTokenInfo();
        dispatchLoginEvent(account, gameToken, tokenInfo.getTokenValue());
        log.info("登录成功，account={}, loginMethod={}, device={}", account, accountType.getKey(), device.getKey());
        return tokenInfo;
    }

    void dispatchLoginEvent(String account, String gameToken, String sessionToken) {
        if (gameToken == null) return;
        Map<String, String> payload = new HashMap<>();
        payload.put("account", account);
        payload.put("token", gameToken);
        if (sessionToken != null && !sessionToken.isBlank()) payload.put("sessionToken", sessionToken);
        // 密码/动态码路径是合法放行生产者；后续换服只消费这次已验证出的游戏会话，不再要码。
        payload.put("confirmed", "true");
        Dami.bus().send("LoginEvent", payload);
    }
}
