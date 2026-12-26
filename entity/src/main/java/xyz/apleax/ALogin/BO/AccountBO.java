package xyz.apleax.ALogin.BO;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

/**
 * @author Apleax
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class AccountBO {
    private String account;
    private String algorithm;
    private Long bindQqAccountTime;
    private String email;
    private UUID mcUuid;
    private String nickName;
    private String password;
    private Long qqAccount;
    private Long registrationTime;
    private String salt;
    private Long lastChangeNickNameTime;
    private String previousName;
}
