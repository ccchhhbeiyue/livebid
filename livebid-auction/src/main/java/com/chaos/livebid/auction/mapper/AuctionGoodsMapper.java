package com.chaos.livebid.auction.mapper;

import com.chaos.livebid.auction.entity.AuctionGoods;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 拍品数据访问。
 * <p>
 * 为什么从注解 SQL 改成 XML：
 * 注解里写不下动态 SQL（出价流水的筛选、拍品列表的多条件分页、按房间+状态的组合查询），
 * 而字符串拼接的注解 SQL 既是可读性问题也是注入风险来源。
 * 更实际的考量是：XML 里的 SQL 可以整段复制到客户端执行来复现慢查询，
 * 注解里的拼接串做不到 —— 排查性能时这个差别很大。
 */
@Mapper
public interface AuctionGoodsMapper {

    /**
     * 新增拍品。返回影响行数而非 void：
     * void 会让"一条都没插入"和"插入成功"在调用处不可区分，
     * 而 batch/条件写场景下这个区分是必需的。
     * 主键通过 useGeneratedKeys 回填进入参对象的 goodsId 字段（见 XML）。
     */
    int insert(AuctionGoods auctionGoods);

    /**
     * 仅当拍品处于未开始状态时删除。
     * <p>
     * 方法名为什么是 deleteIfNotStarted 而不是 deleteById：
     * 如果叫 deleteById，签名看起来是无条件删除，调用者会以为它总能删掉；
     * 而 SQL 里偷加了 status 条件后，"返回 0" 变成一种调用者不会注意到的失败。
     * <b>方法名必须说清它承诺了什么</b>，返回影响行数而不是 void 也服务于此。
     * <p>
     * 为什么把状态守卫写进 WHERE，而不是先在 service 里查一次再判状态：
     * 后者是 check-then-act，两步之间这个拍品可能已被开拍，
     * 于是会误删一个正在竞拍的拍品。单条带条件的 DELETE 由 MySQL 行锁保证原子。
     * <b>“用一条语句同时完成判定与动作”</b> —— 这一原则在阶段1-3 的 Redis Lua
     * 出价上是同一个思想在另一个尺度上的应用，区别只是行锁换成了单线程串行。
     * 本项目会反复使用这个模式：能合并成一次原子操作就不要拆成两步。
     */
    int deleteIfNotStarted(Long goodsId);

    /**
     * 商家编辑自己拍品的可编辑列，带乐观锁。
     * <p>
     * 注意方法名里的 bySeller：它<b>刻意不包含</b> status / current_price / top_user_id。
     * 这是权限边界在数据层的表达 —— 竞拍引擎写这些列，商家不能写。
     * 如果做成一个"什么都允许的 update(goods)"，商家传个 status=3 就能把自己标记为已成交。
     * <b>接口的字段白名单是第一道防线，而不是前端不给输入框。</b>
     */
    int updateEditableBySeller(AuctionGoods auctionGoods);

    AuctionGoods selectById(Long goodsId);

    /**
     * 按房间查拍品，status 可为 null 表示不过滤。
     * 用 @Param 显式命名：多参数方法不加 @Param，XML 里只能拿 arg0/param1，
     * 编译期不报错、运行期才炸，是 MyBatis 最常见的低级故障。
     */
    List<AuctionGoods> selectByRoomId(@Param("roomId") Long roomId,
                                     @Param("status") Integer status);
}
