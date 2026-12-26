package com.chaos.livebid.remote.adapter;

import com.chaos.livebid.api.UserQueryApi;
import com.chaos.livebid.remote.client.UserInternalClient;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;

/**
 * {@link UserQueryApi} 的远程适配器：Feign 调用 livebid-user 的批量昵称接口（阶段4）。
 * <p>
 * 【空集合短路在本地完成】
 * 契约写死"入参为空集合不触达 DB"—— 拆服务后变成"不发起 HTTP 请求"，
 * 否则排行榜在没人出价时会白打一次 user 服务。
 * <p>
 * 【返回 null 兜底成空 Map】
 * 契约承诺"永不为 null"；传输层若解出 null（异常响应等），
 * 这里兜成空 Map 让调用方按"全查不到"降级成占位昵称，而不是 NPE 500。
 */
@Component
public class UserQueryApiFeignAdapter implements UserQueryApi {

    private final UserInternalClient client;

    public UserQueryApiFeignAdapter(UserInternalClient client) {
        this.client = client;
    }

    @Override
    public Map<Long, String> findNicknamesByIds(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> result = client.findNicknames(userIds);
        return result == null ? Map.of() : result;
    }
}
