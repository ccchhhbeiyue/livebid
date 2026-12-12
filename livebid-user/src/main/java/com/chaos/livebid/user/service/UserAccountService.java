package com.chaos.livebid.user.service;

import com.chaos.livebid.user.dto.LoginRequest;
import com.chaos.livebid.user.dto.LoginResponse;
import com.chaos.livebid.user.dto.UserRegisterRequest;

/**
 * 用户账号的用例入口。
 * <p>
 * 接口与实现分离的理由与 auction 域一致：controller 依赖接口，
 * 阶段2 压测时要替换成带延迟/故障注入的实现，不必动 web 层一行代码。
 */
public interface UserAccountService {

    /**
     * 注册一个新账号，角色固定为观众。
     * <p>
     * 幂等性由 {@code uk_username} 唯一键保证：并发注册同一个登录名时，
     * 恰好一个成功、其余收到 {@code UserResultCode.USERNAME_DUPLICATED}，
     * 不会出现两个同名账号，也不需要分布式锁。
     *
     * @param request 已通过 Bean Validation 的注册入参
     * @return 新建账号的 userId
     * @throws com.chaos.livebid.common.exception.BusinessException 登录名已被注册时
     */
    Long register(UserRegisterRequest request);

    /**
     * 登录校验并签发访问令牌。
     * <p>
     * 「账号不存在」与「密码错误」返回同一个 {@code UserResultCode.LOGIN_FAILED}
     * （防用户名枚举），且实现层对齐两条路径的耗时（防时间侧信道）；
     * 禁用账号返回 {@code UserResultCode.USER_DISABLED}。
     *
     * @param request 已通过 Bean Validation 的登录入参
     * @return 令牌与用户摘要
     * @throws com.chaos.livebid.common.exception.BusinessException 凭证错误或账号被禁用时
     */
    LoginResponse login(LoginRequest request);
}
