package com.chaos.livebid.user.controller;

import com.chaos.livebid.api.UserQueryApi;
import io.swagger.v3.oas.annotations.Hidden;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * user 服务的内部接口控制器（阶段4 新增）：Feign 调用入口，只暴露 /internal/users/**。
 * <p>
 * 【当前只有一个端点：批量查昵称】
 * 对应 UserQueryApi.findNicknamesByIds，真实调用方是 auction 的排行榜。
 * 契约天生批量，远程化后仍是一次 HTTP 往返（POST body 传 ID 数组 ——
 * 不用 GET + 查询串：ID 数量随榜单长度增长，查询串长度与日志可读性都不可控）。
 * <p>
 * 【安全兜底】
 * 网关无 /internal 路由；直连 8081 也过不了 InternalTokenFilter 的 X-Internal-Token 校验。
 */
@Hidden // 内部接口不进公开 OpenAPI 文档（user 自己的文档在 /users/v3/api-docs）
@RestController
@RequestMapping("/internal/users")
public class UserInternalController {

    private final UserQueryApi userQueryApi;

    public UserInternalController(UserQueryApi userQueryApi) {
        this.userQueryApi = userQueryApi;
    }

    /** 批量查展示昵称：返回 userId → nickname，查不到的 ID 不在 Map 里 */
    @PostMapping(value = "/nicknames", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<Long, String> nicknames(@RequestBody List<Long> userIds) {
        return userQueryApi.findNicknamesByIds(userIds);
    }
}
