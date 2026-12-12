package com.chaos.livebid.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 注册入参。
 * <p>
 * 【为什么没有 role 字段】
 * 注册一律是观众（role=0），商家与运营只能由后台分配。
 * 客户端能自报角色，等于任何人都能把自己注册成商家然后开播卖货 ——
 * 这不是"校验不严"，是把授权模型整个交出去了。
 * 同理 status / credit 也不在这里：它们由 DB 默认值决定，见 Mapper 的 insert。
 * <p>
 * 【约束与表定义逐条对齐】（user_account，见 V1__init_schema.sql）
 * <pre>
 *   username VARCHAR(64)  ->  @Size(max = 64) + @Pattern(字符集)
 *   nickname VARCHAR(64)  ->  @Size(max = 64)
 *   password VARCHAR(100) ->  存 BCrypt 密文(60)，明文上限由 @Size(max = 32) 控制
 * </pre>
 * 在边界上拒绝，而不是截断后入库：截断会让"我以为注册的是 abcdefg1"
 * 变成"实际存的是 abcdef"，登录时永远对不上，且无任何报错。
 */
@Data
public class UserRegisterRequest {

    /**
     * 登录名：字母/数字/下划线，4~64 位。
     * <p>
     * 字符集收得比"非空"严，理由有三：
     * 其一，登录名会出现在 @ 提及、客服工单等人工场景，含空格或控制字符会造成歧义；
     * 其二，它将来可能进 URL（/users/{username}），特殊字符需要转义，徒增攻击面；
     * 其三，统一字符集让"用户名长什么样"成为一条可以写进产品文档的规则，
     * 而不是"数据库能存什么就能注册什么"。
     * <p>
     * 下限 4 位：太短的登录名（a、ab）既容易被撞也容易被抢注囤积。
     */
    @NotBlank(message = "登录名不能为空")
    @Size(min = 4, max = 64, message = "登录名长度需在 4~64 之间")
    @Pattern(regexp = "^[A-Za-z0-9_]+$", message = "登录名只能包含字母、数字、下划线")
    private String username;

    /**
     * 展示昵称。允许 emoji（直播场景的硬需求），所以不做字符集限制。
     * <p>
     * 一个已知的保守偏差：MySQL 的 VARCHAR(64) 按**字符**计数，一个 emoji 算 1；
     * 而 Java 的 {@code @Size} 按 UTF-16 码元计数，一个 emoji（代理对）算 2。
     * 于是 40 个 emoji 的昵称（DB 完全存得下）会被这里拒绝。
     * 刻意接受这个偏差：校验宁严勿松，拒绝是有明确提示的正常 400，
     * 放行后再撞 DB 的 1406 错误才是无法向用户解释的 500。
     */
    @NotBlank(message = "昵称不能为空")
    @Size(max = 64, message = "昵称最长 64 个字符")
    private String nickname;

    /**
     * 明文密码，只在本次请求的内存里存在，落库前必须变成 BCrypt 密文。
     * <p>
     * 8~32 位且必须同时含字母和数字。下限 8 是对抗字典爆破的最低门槛；
     * 上限 32 不是安全考虑而是可用性考虑 —— 真需要更长密码的人
     * 应该用密码管理器生成随机串，而不是手敲 64 位。
     * <p>
     * 注意 BCrypt 自身有 72 字节截断行为：超过 72 字节的输入，
     * 多出来的部分<b>不参与哈希</b>且不报错。若不限上限，
     * "password...（100 位）" 与它的前 72 字节会哈希出同一个值，
     * 用户改密码改了个寂寞。32 位上限把这条路彻底堵在截断线以下。
     */
    @NotBlank(message = "密码不能为空")
    @Size(min = 8, max = 32, message = "密码长度需在 8~32 之间")
    @Pattern(regexp = "^(?=.*[A-Za-z])(?=.*\\d).+$", message = "密码需同时包含字母和数字")
    private String password;
}
