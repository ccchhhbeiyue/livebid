package com.chaos.livebid.remote.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.util.Collection;
import java.util.Map;

/**
 * user 服务的内部接口 Feign 客户端（阶段4 新增）：排行榜批量查昵称。
 * <p>
 * 对应 {@code UserQueryApi.findNicknamesByIds}：真实调用方（auction 的排行榜）
 * 一次要前 N 名出价人的昵称，所以接口天生是批量的，Feign 只做一次 HTTP 往返。
 */
@FeignClient(name = "livebid-user", contextId = "userInternalClient", path = "/internal/users")
public interface UserInternalClient {

    /** 批量查展示昵称：返回 userId → nickname，查不到的 ID 不在 Map 里 */
    @PostMapping(value = "/nicknames", produces = MediaType.APPLICATION_JSON_VALUE)
    Map<Long, String> findNicknames(@RequestBody Collection<Long> userIds);
}
