package com.chaos.livebid.user.controller;

import com.chaos.livebid.common.api.Result;
import com.chaos.livebid.user.dto.LoginRequest;
import com.chaos.livebid.user.dto.LoginResponse;
import com.chaos.livebid.user.dto.UserRegisterRequest;
import com.chaos.livebid.user.service.UserAccountService;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户账号的 HTTP 入口。
 * <p>
 * 【路径是 /users 而不是 /user/register】
 * 注册在 HTTP 语义上就是"创建一个用户资源"，POST /users 与 POST /goods 同构。
 * 动词不进 URL：/users/register 会把"创建"这个动作固化成路径的一部分，
 * 将来若有后台批量导入用户（同样是创建），就得再发明一个 /users/batchRegister，
 * 而 REST 的答案始终只是 POST /users 加上不同的凭证。
 */
@Slf4j
@RestController
@RequestMapping("/users")
public class UserAccountController {

    private final UserAccountService userAccountService;

    public UserAccountController(UserAccountService userAccountService) {
        this.userAccountService = userAccountService;
    }

    /**
     * 注册。返回新建的 userId，理由与 POST /goods 相同：
     * 前端注册成功后要立刻跳登录页或写入本地状态，
     * 空 Result 会逼它再发一次查询去"找自己"。
     * <p>
     * 【@Valid 是这条链路上唯一执行 DTO 注解的地方】
     * 少了它，@NotBlank/@Size/@Pattern 写得再全也不会跑，且不报任何错 ——
     * 阶段0-4 已经为这个静默失效付过学费。
     * <p>
     * 【本接口是阶段1-1/c 之前唯一一个不需要登录就能调的写接口】
     * 鉴权拦截器上线时，白名单里只会有 /users（注册）与登录路径，
     * 其余一律要求 JWT。见阶段1-1/c。
     */
    @PostMapping
    public Result<Long> register(@Valid @RequestBody UserRegisterRequest request) {
        return Result.success(userAccountService.register(request));
    }

    /**
     * 登录：校验凭证并签发访问令牌。
     * <p>
     * 【为什么这个路径带"动词" /users/login】
     * 注册处立下的"动词不进 URL"管的是资源 CRUD；登录是一条命令
     * （校验 + 签发），不创建任何前端后续要操作的资源。
     * REST 原教旨会把它建模成 POST /sessions（创建会话资源），
     * 但行业惯例与前端直觉都是 /users/login —— 惯例与原教旨冲突时跟惯例走，
     * 代价只是一条解释权衡的注释，收益是前端零学习成本。
     * <p>
     * 【失败语义】凭证错误 40101、禁用 40301，两者都不泄露账号是否存在以外的信息；
     * 详见 UserResultCode 与实现类的注释。
     */
    @PostMapping("/login")
    public Result<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        return Result.success(userAccountService.login(request));
    }
}
