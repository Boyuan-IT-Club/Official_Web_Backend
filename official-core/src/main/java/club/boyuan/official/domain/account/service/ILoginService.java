package club.boyuan.official.domain.account.service;

import club.boyuan.official.domain.account.dto.LoginDTO;
import club.boyuan.official.common.dto.ResponseMessage;

public interface ILoginService {
    ResponseMessage<?> loginByEmailPassword(String email, String password);
    ResponseMessage<?> loginByEmailCode(String email, String code);
    ResponseMessage<?> loginByPhonePassword(String phone, String password);
    ResponseMessage<?> loginByPhoneCode(String phone, String code);
    ResponseMessage<?> loginByUsernamePassword(String username, String password);

    /**
     * 基于有效 SSO 会话实时查询最新角色与权限并签发绑定 sid 的 JWT。
     */
    ResponseMessage<?> issueSessionToken(Integer userId, String sessionId);

    /**
     * 生成验证码
     * @param identifier 标识符（手机号或邮箱）
     * @return 生成的验证码
     */
    String generateVerificationCode(String identifier);

    /**
     * 保存验证码到Redis
     * @param identifier 标识符（手机号或邮箱）
     * @param code 验证码
     * @param expireSeconds 过期时间（秒）
     */
    void saveVerificationCode(String identifier, String code, long expireSeconds);

    /**
     * 验证验证码
     * @param identifier 标识符（手机号或邮箱）
     * @param code 待验证的验证码
     * @return 如果验证码有效则返回true，否则返回false
     */
    boolean verifyVerificationCode(String identifier, String code);
}