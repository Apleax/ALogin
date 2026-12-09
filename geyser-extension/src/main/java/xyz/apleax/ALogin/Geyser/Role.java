package xyz.apleax.ALogin.Geyser;

/**
 * 扩展角色: 登录侧(表单登录/签发票据)或游戏侧(消费票据/注入 cookie)
 *
 * @author Apleax
 */
public enum Role {
    /**
     * 登录侧: 排在登录服前面, 负责表单登录与把客户端转到游戏侧 Geyser
     */
    LOGIN("login"),
    /**
     * 游戏侧: 排在游戏服(或代理)前面, 负责消费票据并回注 alogin cookie
     */
    GAME("game");

    private final String value;

    Role(String value) {
        this.value = value;
    }

    /**
     * 配置文件里写的值(login/game)
     */
    public String value() {
        return value;
    }

    /**
     * 解析角色: 只接受 login/game(大小写不敏感, 忽略首尾空白), 其它返回 null
     */
    public static Role from(String value) {
        if (value == null) return null;
        String trimmed = value.strip();
        for (Role role : values()) {
            if (role.value.equalsIgnoreCase(trimmed)) return role;
        }
        return null;
    }
}
