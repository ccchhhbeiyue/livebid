package com.chaos.livebid.user.api;

import com.chaos.livebid.common.api.ResultCode;

/**
 * 用户域专属结果码。
 * <p>
 * 分层规则与 {@code AuctionResultCode} 一致：common 只放通用码，
 * 业务码留在业务模块，否则 common 会膨胀成人人都依赖、谁都不敢动的垃圾场。
 * <p>
 * 【段位规则】前 3 位对齐 HTTP 状态，后 2 位是域内序号。
 * 401xx = 凭证问题，403xx = 有权但被禁，409xx = 与现有数据冲突。
 * <p>
 * 【序号是预留式的】码值一旦发布给前端就不能改 ——
 * 改了等于悄悄破坏所有已经写好的前端分支判断。
 * 所以这里一次性把阶段1-1 会用到的码位固定下来：
 * 1-1/a 用 40901，1-1/b 用 40101/40301，1-1/c 用 40102/40302，
 * 后续插入不会引起既有码值变动。
 */
public enum UserResultCode implements ResultCode {

    // ===== 401xx 凭证问题 =====

    /**
     * 登录名或密码错误。
     * <p>
     * ★ 刻意不区分「用户不存在」和「密码不对」，两种情况返回同一个码同一句话。
     * 区分开来（比如提示"该用户名未注册"）等于给攻击者提供一个
     * <b>用户名枚举 oracle</b>：拿一份常见用户名列表逐个试，
     * 看哪个提示不一样，就能确认哪些账号真实存在，再集中爆破密码。
     * 模糊提示把这条侦察路径彻底堵死。代价（用户分不清自己输错了哪样）
     * 由前端文案承担："用户名或密码错误"。
     */
    LOGIN_FAILED(40101, "用户名或密码错误"),

    /**
     * 令牌缺失、伪造或过期。
     * <p>
     * 与 LOGIN_FAILED 分开：密码错了要去登录页<b>重试凭证</b>，
     * 令牌坏了（过期/被篡改）前端该做的是<b>静默重新登录</b>或提示会话失效，
     * 两个分支的交互完全不同。三种原因（没带/伪造/过期）合并成一个码，
     * 是因为对前端而言处置动作相同，且细分会泄露"这个令牌曾经存在过"。
     */
    TOKEN_INVALID(40102, "登录状态无效或已过期"),

    // ===== 403xx 账号状态 =====

    /**
     * 账号被禁用。与 LOGIN_FAILED 分开，是因为处理方式不同：
     * 密码错了可以重试，被禁了重试一万次也没用，前端该引导去找客服申诉。
     * 而且这里<b>可以</b>承认账号存在 —— 请求者已经拿出了正确的密码，
     * 枚举攻击的前提（不知道密码）不成立了，模糊化不再有价值。
     */
    USER_DISABLED(40301, "账号已被禁用，请联系客服"),

    /**
     * 身份确认但角色不够。与 401xx 的分界：401 是"我不知道你是谁"，
     * 403 是"我知道你是谁但你不配" —— 前端前者跳登录、后者提示无权限，
     * 分错码前端的分支逻辑就全错。
     */
    FORBIDDEN(40302, "无权访问该资源"),

    // ===== 409xx 与现有数据冲突 =====

    /**
     * 登录名已被注册。
     * <p>
     * 触发路径不是"先查后插"的判重，而是 insert 撞上 {@code uk_username}
     * 唯一键抛出的 DuplicateKeyException —— 见 UserAccountServiceImpl 的说明。
     */
    USERNAME_DUPLICATED(40901, "该登录名已被注册");

    private final int code;
    private final String message;

    UserResultCode(int code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public int getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return message;
    }
}
