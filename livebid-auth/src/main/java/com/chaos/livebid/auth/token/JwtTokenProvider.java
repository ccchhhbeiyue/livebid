package com.chaos.livebid.auth.token;

import com.chaos.livebid.auth.config.JwtProperties;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.exception.BusinessException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

/**
 * 访问令牌签发与验签器：只知道「怎么签、怎么验、签多久」，不知道 HTTP、不知道数据库。
 * <p>
 * 【阶段4 为什么从 livebid-user 搬到 livebid-auth】
 * 拆分前「签发 + 验签」都在单体里的 user 域；拆分后验签在网关（livebid-gateway）、
 * 签发仍在 livebid-user 服务 —— 两边必须用同一份实现（同一密钥、同一算法、同一 claims 解析），
 * 放共享库是唯一的单一真相源。
 * <p>
 * 【JWT 是什么，一段话版】
 * token = base64url(header) + "." + base64url(payload) + "." + base64url(signature)。
 * header 声明算法；payload 是 claims（本类放 sub/role/iat/exp/iss）；
 * signature = 用密钥对前两段原文做 HMAC —— 改 payload 任何一个字符，
 * 重算的签名就对不上，所以 JWT <b>防篡改</b>。
 * 但 base64url 是编码不是加密，payload 谁都解得开，所以 claims 里
 * <b>绝不放敏感信息</b>（密码、手机号、身份证）。防篡改 ≠ 保密。
 * <p>
 * 【claims 为什么只有这几个】
 * sub=userId：授权判断只需要"是谁"；role：鉴权只认它，不放就得每请求查一次库，
 * 无状态白做；不放 nickname：展示信息随时可改，放进 token 等于缓存一份会过期的副本；
 * iss：多环境共存时防止测试环境令牌拿到生产用。
 */
public class JwtTokenProvider {

    /**
     * 签发者。写死常量而非配置：它标识的是"哪个系统签的"，
     * 同一系统的所有实例必须一致，没有按环境变化的理由。
     */
    private static final String ISSUER = "livebid";

    /** HS256 的密钥下限：256bit = 32 字节，RFC 7518 第 3.2 节。 */
    private static final int MIN_KEY_BYTES = 32;

    private final SecretKey secretKey;
    private final Duration accessTokenTtl;
    private final Clock clock;

    public JwtTokenProvider(JwtProperties properties, Clock clock) {
        // ★ 占位符自检：@ConfigurationProperties 绑定对解析不了的占位符是
        //   【静默保留原文】的（与 @Value 的立即报错不同）—— 环境变量没设时，
        //   secret 字段会收到字面量 "${JWT_SECRET}"，
        //   一路走到 Keys.hmacShaKeyFor 才以 WeakKeyException 的形式爆出来，
        //   报错信息完全指不到「环境变量没设」这个真因。
        //   所以在这里显式自检，把失败原因说成人话。
        String secret = properties.secret();
        if (secret == null || secret.isBlank() || secret.startsWith("${")) {
            throw new IllegalStateException(
                    "环境变量 JWT_SECRET 未设置（或占位符未解析）。"
                            + "配置方式见 application.yml 的 jwt.secret 注释。");
        }
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < MIN_KEY_BYTES) {
            throw new IllegalStateException(
                    "JWT_SECRET 至少需要 " + MIN_KEY_BYTES + " 字节（HS256 的 256bit 下限），当前 "
                            + keyBytes.length + " 字节。");
        }
        this.secretKey = Keys.hmacShaKeyFor(keyBytes);
        this.accessTokenTtl = properties.accessTokenTtl();
        this.clock = clock;
    }

    /**
     * 为已通过认证的账号签发访问令牌。
     * <p>
     * 【阶段4 解耦】原签名是 {@code createAccessToken(UserAccount account)}（依赖 user 域实体），
     * 搬到共享库后改为只收 userId / role 两个原语 —— 认证库不认识任何业务实体，
     * 调用方（livebid-user 的 UserAccountServiceImpl）从实体上取这两个字段传进来。
     *
     * @param userId 已通过认证的用户 ID
     * @param role   角色（1=观众/普通用户，2=运营）
     * @return 紧凑序列化的 JWT 字符串
     */
    public String createAccessToken(Long userId, Integer role) {
        // 3-1 时钟对齐：iat/exp 取自统一 Clock，令牌有效期判定与应用其他时间源同源
        Instant now = Instant.now(clock);
        return Jwts.builder()
                .issuer(ISSUER)
                // 规范里 sub 是字符串类型，userId 用 String.valueOf 转换而不是塞自定义 claim，
                // 是为了让任何标准 JWT 工具（网关、调试器）都能直接读懂"这是谁"。
                .subject(String.valueOf(userId))
                .claim("role", role)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(accessTokenTtl)))
                // ★ 显式钉死 HS256，而不是用 signWith(key) 让 jjwt 按密钥长度自动挑算法：
                //   算法是契约的一部分（签发与网关验签都按它来），
                //   不能因为运维换了个更长的密钥就从 HS256 漂移到 HS512。
                .signWith(secretKey, Jwts.SIG.HS256)
                .compact();
    }

    /**
     * 令牌有效期秒数，供登录响应回给前端做倒计时。
     */
    public long ttlSeconds() {
        return accessTokenTtl.toSeconds();
    }

    /**
     * 解析并验签，返回当前登录人。
     * <p>
     * 【这一次调用验了三件事】
     * 签名是否本密钥所签（改过任何一个字符都对不上）、是否过期（exp，
     * jjwt 自动检查）、签发者是否本系统（iss，下面手动比对）。
     * <p>
     * 【失败统一翻译成 40102】
     * 签名不符、过期、格式非法在 jjwt 里是不同异常，但对前端而言
     * 处置动作相同（重新登录），细分只会泄露「这个令牌曾经存在过」。
     * <p>
     * 【不验的事：撤销黑名单】
     * 无状态令牌在过期前无法单独撤销（禁用账号已发令牌仍可用），
     * 补偿手段是遗留项，见开发日志。
     *
     * @param token 紧凑序列化的 JWT 字符串
     * @return 解析出的登录人
     * @throws BusinessException 令牌缺失以外的任何验签失败（CommonResultCode.TOKEN_INVALID 40102）
     */
    public LoginUser parseAndVerify(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(secretKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            if (!ISSUER.equals(claims.getIssuer())) {
                throw new BusinessException(CommonResultCode.TOKEN_INVALID);
            }
            return new LoginUser(Long.valueOf(claims.getSubject()), claims.get("role", Integer.class));
        } catch (JwtException | IllegalArgumentException e) {
            // IllegalArgumentException 覆盖 Base64 解码失败等格式非法；
            // ExpiredJwtException / SignatureException 等都是 JwtException 子类。
            throw new BusinessException(CommonResultCode.TOKEN_INVALID);
        }
    }
}
