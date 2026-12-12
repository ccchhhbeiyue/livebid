package com.chaos.livebid.user.service.impl;

import com.chaos.livebid.api.UserQueryApi;
import com.chaos.livebid.user.entity.UserAccount;
import com.chaos.livebid.user.mapper.UserAccountMapper;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link UserQueryApi} 的用户域实现。
 * <p>
 * 与 room 域的 RoomQueryApiImpl 同一个装配模式：契约在 api、实现在数据的主人这里、
 * 运行期由 app 的组件扫描装配进调用方的构造器。业务模块之间编译期互不可见，
 * 依赖方向永远指向 api。
 * <p>
 * 刻意薄：一次批量查询 + 列表转映射，没有任何业务规则 ——
 * 跨域契约的实现层只该是"数据主人的一次代言"。
 */
@Component
public class UserQueryApiImpl implements UserQueryApi {

    private final UserAccountMapper userAccountMapper;

    public UserQueryApiImpl(UserAccountMapper userAccountMapper) {
        this.userAccountMapper = userAccountMapper;
    }

    @Override
    public Map<Long, String> findNicknamesByIds(Collection<Long> userIds) {
        // 空集合短路：MyBatis 的 IN () 是语法错误，而且"没人出价"时压根不该碰 DB。
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        List<UserAccount> accounts = userAccountMapper.selectNicknamesByIds(userIds);
        // 手工装填而非 Collectors.toMap：后者遇到 null value 会抛 NPE，
        // 而昵称为 null 是"脏数据"这类不该让排行榜 500 的情况。
        Map<Long, String> nicknames = new HashMap<>(accounts.size());
        for (UserAccount account : accounts) {
            if (account.getNickname() != null) {
                nicknames.put(account.getUserId(), account.getNickname());
            }
        }
        return nicknames;
    }
}
