package com.chaos.livebid.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 登录入参。
 * <p>
 * 【为什么登录端也限 password 最大 32】
 * BCrypt 只取输入的前 72 字节。不限长的话，攻击者提交几 KB 的"密码"，
 * 服务端会先收完带宽、再完整跑一次几十毫秒的 BCrypt 才拒绝 ——
 * 等于递给他一个现成的 CPU 消耗入口。上限与注册端一致，契约统一。
 * <p>
 * 【为什么登录端不校验 username 的字符集】
 * 格式非法的登录名在库里必然不存在，走 40101 与"用户不存在"同路径，
 * 不额外泄露信息；多一条 @Pattern 反而让"格式错"和"不存在"在状态码上分叉，
 * 给枚举攻击多一个观察点。只保留长度上限挡住超大输入即可。
 */
@Data
public class LoginRequest {

    @NotBlank(message = "登录名不能为空")
    @Size(max = 64, message = "登录名长度不能超过 64")
    private String username;

    @NotBlank(message = "密码不能为空")
    @Size(max = 32, message = "密码长度需在 8~32 之间")
    private String password;
}
