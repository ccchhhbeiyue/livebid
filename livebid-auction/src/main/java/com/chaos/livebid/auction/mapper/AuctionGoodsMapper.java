package com.chaos.livebid.auction.mapper;

import com.chaos.livebid.auction.dto.AuctionGoodsPageQuery;
import com.chaos.livebid.auction.entity.AuctionGoods;
import org.apache.ibatis.annotations.Mapper;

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
     * 统计满足查询条件的总行数，供分页结果的 total 与 pages 使用。
     * <p>
     * 返回 long 而不是 int：COUNT(*) 在 JDBC 里天然是 BIGINT，
     * 与 {@code PageResult.total} 的类型对齐，避开一次"将来可能要改"的窄化转换。
     * <p>
     * 【为什么单独一条 count，而不是让 PageHelper 之类的插件自动生成】
     * 插件靠拦截器改写 SQL，好处是少写一条语句，代价是"最终执行的 SQL 是什么"
     * 变得不确定 —— 排查慢查询时无法把语句整段复制到客户端 EXPLAIN。
     * 本项目在出价链路上追求完全可控，持久层不引入字节码增强是同一取向的延续。
     * 另外插件普遍靠 ThreadLocal 传递分页参数，阶段2 的虚拟线程高并发下
     * 一旦出现异步切换就可能串页，那类故障几乎无法复现。
     */
    long countByQuery(AuctionGoodsPageQuery query);

    /**
     * 按查询条件取一页拍品。
     * <p>
     * 入参是对象而不是多个 @Param 参数：{@link AuctionGoodsPageQuery} 继承了
     * {@code PageQuery}，所以 XML 里 #{roomId}、#{status}、#{offset}、#{pageSize}
     * 全部平级可取（MyBatis 用反射沿继承链找 getter，父类的 getOffset() 一样能拿到）。
     * <p>
     * 与 countByQuery 必须共用同一份 WHERE 条件，否则 total 与 list 会对不上 ——
     * 前端显示"共 42 条"却翻不出第 3 页。落地手段是 XML 里抽出的 pageWhere 片段。
     */
    List<AuctionGoods> selectPage(AuctionGoodsPageQuery query);
}
