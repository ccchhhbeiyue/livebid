package com.chaos.livebid.user.mapper;

import com.chaos.livebid.user.entity.UserAccount;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Collection;
import java.util.List;

/**
 * user_account 表的持久化入口。
 * <p>
 * 【只声明当前真被调用的两个方法】
 * 不为"以后可能要按 ID 查、按角色查"预先补全接口 ——
 * 没人调用的 Mapper 方法是没有测试覆盖的死代码，
 * 而它的 SQL 仍然会在启动时被 MyBatis 解析、仍然会随表结构变更而腐化。
 * 需要时再加，加的那一次自然会把对应的测试一起写上。
 */
@Mapper
public interface UserAccountMapper {

    /**
     * 插入新账号，只写客户端能决定的三列：username / nickname / password。
     * <p>
     * role / credit / status / create_time / update_time 刻意不出现在列清单里，
     * 交给 DB 的 DEFAULT 填（0 / 100 / 1 / NOW(3) / NOW(3)）。
     * 理由：默认值只能有一个真相源。若 Java 侧也写一份 {@code setRole(0)}，
     * 将来产品把新用户初始信用分改成 80，就要同时改 V1 的 DEFAULT 和这里的代码，
     * 漏改任何一处都不会报错，只会让两批用户的初始分不一样。
     * <p>
     * 主键经 useGeneratedKeys 回填到 {@code userId}，service 层 insert 后直接取用。
     *
     * @return 影响行数，正常为 1
     */
    int insert(UserAccount account);

    /**
     * 按登录名查账号，登录与注册判重（撞唯一键前的存在性检查不需要，
     * 但登录必须靠它取回密文做 BCrypt 比对）都走这里。
     * <p>
     * 走 {@code uk_username} 唯一索引，恒定一次索引查找。
     * 返回 null 表示不存在 —— 调用方必须处理 null，
     * 这也是登录"模糊提示"的实现前提（见 UserAccountServiceImpl#login 的说明，阶段1-1/b）。
     *
     * @param username 登录名，非空
     */
    UserAccount selectByUsername(@Param("username") String username);

    /**
     * 按主键批量查账号，只取展示排名所需的 user_id 与 nickname 两列。
     * <p>
     * 调用方是 {@code UserQueryApi}（1-4 排行榜）。故意不复用 {@code baseColumns}：
     * 那份列清单含 password，而本方法的结果会顺着跨域契约流进 auction 域 ——
     * 少查一列，密文就少一条可能的泄露路径。
     * <p>
     * 走主键索引的 IN 查找，前 N 名（通常 ≤ 20）恒定一次往返。
     * 入参为空集合时由实现层短路返回空集合，绝不拼出 {@code IN ()}。
     *
     * @param userIds 用户 ID 集合，非空
     */
    List<UserAccount> selectNicknamesByIds(@Param("userIds") Collection<Long> userIds);
}
