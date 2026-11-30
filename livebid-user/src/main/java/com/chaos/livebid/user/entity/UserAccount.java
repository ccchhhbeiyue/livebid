package com.chaos.livebid.user.entity;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 用户账号，对应表 user_account。
 * <p>
 * 类名与表名的对应关系：表叫 user_account 是为了规避 MySQL 里 user 既是系统表名又是
 * USER() 函数名的歧义；类名跟着表名走，看代码就能定位到表，这个一致性在排查 SQL 时很省时间。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class UserAccount {

    /**
     * 主键用 Long 而非 Integer：阶段4 引入雪花 ID（64 位）后 Integer 会溢出。
     * 数据库列是 BIGINT UNSIGNED，理论上界 2^64-1 超过 Long，
     * 但自增 ID 与雪花 ID 都在 Long 正数范围内，所以不需要 BigInteger。
     */
    private Long userId;

    private String username;

    /**
     * 展示昵称，与 username 分离：登录名要求唯一且稳定，昵称允许随时改、允许 emoji。
     * emoji 能存进去的前提是表字符集为 utf8mb4，用 MySQL 的 utf8(3字节) 会抛
     * Incorrect string value —— 直播场景下这是必现故障，不是理论问题。
     */
    private String nickname;

    /**
     * @JsonIgnore 是这里的关键：BCrypt 密文一旦随实体一起序列化进响应体，
     * 就等于把密码哈希公开给任何调用方，离线爆破只是时间问题。
     * <p>
     * 为什么不用 @JsonInclude(NON_NULL) 之类的方案：那种做法依赖"我保证不给 password 赋值"，
     * 是约定而非强制。@JsonIgnore 让"这个字段永远不出现在 JSON 里"成为类型自身的属性，
     * 新增一个返回 UserAccount 的接口时不需要再想起它 —— 安全默认值应当是结构性别的。
     */
    @JsonIgnore
    private String password;

    private String avatar;

    private String phone;

    /**
     * 0观众 1商家 2运营。
     * 用 Byte/Integer 承载，阶段0-4 会换成枚举 + TypeHandler，
     * 因为散落的魔法数字 0/1/2 是状态类 bug 的主要来源。
     */
    private Integer role;

    /**
     * 出价信用分。直播竞拍必须有这个：否则有人恶意抬价到高位后消失，
     * 拍品成交不了还扰乱其他观众判断。低于阈值禁止出价（阶段1-3 接入出价校验）。
     */
    private Integer credit;

    /**
     * 0禁用 1正常。
     * "禁用"用 status 表达而不是删除行：删除会让历史出价流水关联不到人，
     * 且不可逆、无法申诉恢复。业务上的"停用"几乎都该用状态位而不是 DELETE。
     */
    private Integer status;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime createTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private LocalDateTime updateTime;
}
