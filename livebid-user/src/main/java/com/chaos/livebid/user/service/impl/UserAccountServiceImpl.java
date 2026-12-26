package com.chaos.livebid.user.service.impl;

import com.chaos.livebid.common.exception.BusinessException;
import com.chaos.livebid.auth.token.JwtTokenProvider;
import com.chaos.livebid.user.api.UserResultCode;
import com.chaos.livebid.user.dto.LoginRequest;
import com.chaos.livebid.user.dto.LoginResponse;
import com.chaos.livebid.user.dto.UserRegisterRequest;
import com.chaos.livebid.user.entity.UserAccount;
import com.chaos.livebid.user.mapper.UserAccountMapper;
import com.chaos.livebid.user.service.UserAccountService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 注册与登录用例的实现。
 * <p>
 * 【整类只有"装配 + 翻译"两种动作】
 * 校验归 Bean Validation（controller 边界的 @Valid），默认值归 DB，
 * 哈希归 PasswordEncoder，唯一性归 uk_username，签发归 JwtTokenProvider。
 * service 层剩下的职责就是把这几件事按正确顺序串起来，
 * 并把基础设施的异常翻译成业务语义 —— 职责越窄，越不容易藏 bug。
 */
@Slf4j
@Service
public class UserAccountServiceImpl implements UserAccountService {

    /** 账号状态：正常。魔法数字收成一个常量，实体注释里记着将来换枚举 + TypeHandler。 */
    private static final int STATUS_NORMAL = 1;

    /** 授权头方案，RFC 7235。写成常量是因为 1-1/c 的过滤器也要认同一个词。 */
    private static final String BEARER = "Bearer";

    private final UserAccountMapper userAccountMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;

    /**
     * 时序对齐用的dummy密文：启动时拿一个随机串哈希一次，
     * 之后只用于「账号不存在时也跑一次 BCrypt」，比对结果永远丢弃。
     * <p>
     * 为什么在构造器里生成而不是写死常量：写死的密文对应的明文一旦
     * 被人认出来（比如某个教程里的示例哈希），就少了一层心理安全边；
     * 随机明文每次启动都不同，dummy 只承担「消耗时间」这一个职责。
     * 启动多花几十毫秒，无所谓。
     */
    private final String dummyHash;

    public UserAccountServiceImpl(UserAccountMapper userAccountMapper,
                                  PasswordEncoder passwordEncoder,
                                  JwtTokenProvider jwtTokenProvider) {
        this.userAccountMapper = userAccountMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenProvider = jwtTokenProvider;
        this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    @Override
    public Long register(UserRegisterRequest request) {
        UserAccount account = new UserAccount();
        account.setUsername(request.getUsername());
        account.setNickname(request.getNickname());
        // ★ 哈希必须发生在 insert 之前、且只发生这一次。
        // MyBatis 的 SQL 日志会打印 Parameters，若把明文传进 Mapper，
        // 开发期 debug 级别就会把用户密码原样写进日志文件。
        account.setPassword(passwordEncoder.encode(request.getPassword()));

        try {
            userAccountMapper.insert(account);
        } catch (DuplicateKeyException e) {
            // 并发注册同一个登录名：先查后插拦不住这种竞态，唯一键才是真相源。
            // 堆栈记进 WARN 供排查（比如"是不是有人在做撞库式批量注册"），
            // 但响应体只给业务码 —— 内部细节不出边界。
            log.warn("注册撞唯一键 username={}", request.getUsername(), e);
            throw new BusinessException(UserResultCode.USERNAME_DUPLICATED);
        }

        // 只打 ID 与登录名。绝不打 account 整体：它带着 password 密文，
        // 也绝不打 request：它带着明文密码。日志是会被备份和检索的介质。
        log.info("用户注册成功 userId={}, username={}", account.getUserId(), account.getUsername());
        return account.getUserId();
    }

    @Override
    public LoginResponse login(LoginRequest request) {
        UserAccount account = userAccountMapper.selectByUsername(request.getUsername());

        // ★ 时序对齐：账号不存在时也对着 dummy 密文跑一次 BCrypt，
        //   使「不存在」与「密码错」两条路径耗时同量级。
        //   不做这步，攻击者凭响应时间分布就能推断哪些登录名真实存在 ——
        //   消息模糊化堵的是内容通道，这一行堵的是时间通道。
        String hashToVerify = (account != null) ? account.getPassword() : dummyHash;
        boolean passwordOk = passwordEncoder.matches(request.getPassword(), hashToVerify);

        if (account == null || !passwordOk) {
            // 响应体不区分两种情况（防枚举），但内部日志必须区分：
            // 大量 accountExists=false 是用户名枚举扫描，
            // 大量 accountExists=true 是对着真实账号爆破密码，
            // 处置动作不同，这个 flag 是唯一的区分依据。
            log.warn("登录失败 username={}, accountExists={}", request.getUsername(), account != null);
            throw new BusinessException(UserResultCode.LOGIN_FAILED);
        }

        // 状态检查必须在签发之前：禁用账号一个 token 都不该拿到。
        // 反向代价（已签发的 token 在 TTL 内仍可用）记在开发日志遗留项。
        if (account.getStatus() == null || account.getStatus() != STATUS_NORMAL) {
            log.warn("禁用账号尝试登录 userId={}", account.getUserId());
            throw new BusinessException(UserResultCode.USER_DISABLED);
        }

        LoginResponse response = new LoginResponse();
        response.setAccessToken(jwtTokenProvider.createAccessToken(account.getUserId(), account.getRole()));
        response.setTokenType(BEARER);
        response.setExpiresInSeconds(jwtTokenProvider.ttlSeconds());
        response.setUserId(account.getUserId());
        response.setUsername(account.getUsername());
        response.setNickname(account.getNickname());
        response.setRole(account.getRole());

        // 只打 ID 与角色：token 本身等于凭证，进日志等于进备份介质。
        log.info("用户登录成功 userId={}, role={}", account.getUserId(), account.getRole());
        return response;
    }
}
