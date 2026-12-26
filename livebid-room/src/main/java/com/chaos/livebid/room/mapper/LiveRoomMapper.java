package com.chaos.livebid.room.mapper;

import com.chaos.livebid.room.dto.RoomPageQuery;
import com.chaos.livebid.room.entity.LiveRoom;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 直播间持久层。
 * <p>
 * 遵循项目决策「Mapper 跟着调用方一起写」：方法只在存在真实调用方时才加，
 * 签名由调用方的真实需求决定。
 */
@Mapper
public interface LiveRoomMapper {

    /**
     * 新增直播间。roomId 由 useGeneratedKeys 回填到入参对象。
     * <p>
     * room_code 撞号时抛 DuplicateKeyException（uk_room_code 唯一索引），
     * 由 service 换新码重试 —— 不在插入前 SELECT 探重：
     * check-then-act 有竞态窗口，两个并发请求可能同时探到"码可用"，
     * 唯一索引才是不会骗人的裁判。
     */
    int insert(LiveRoom liveRoom);

    /** 按对外房间号查详情。room_code 有唯一索引，命中 0 或 1 行 */
    LiveRoom selectByRoomCode(@Param("roomCode") String roomCode);

    /**
     * 主播开播：0未开播 → 1直播中，写 start_time 与自建流地址 stream_url（2-3）。
     * <p>
     * 归属（anchor_id）与状态（status=0）都写在 WHERE 里而非 service 先查后判：
     * 两个并发开播请求只有一个能命中行，另一个 rows=0 走归因 ——
     * 判定与动作同处一个行锁临界区，天然免竞态（与 goods 的守卫同款）。
     */
    int startByAnchor(@Param("roomCode") String roomCode, @Param("anchorId") Long anchorId,
                      @Param("streamUrl") String streamUrl);

    /** 主播下播自己的房间：1直播中 → 2已结束，写 end_time 并清空 stream_url（流随下播消失） */
    int stopByAnchor(@Param("roomCode") String roomCode, @Param("anchorId") Long anchorId);

    /**
     * 运营强制下播：不限归属，只认状态，同样清空 stream_url。
     * <p>
     * 与 stopByAnchor 拆成两个显式方法而不是 anchorId 传 null 兼职表达"任意"：
     * null 误传会让普通商家把别人的直播下播掉，失败方向必须是多拦而非漏放
     * （goods 的 deleteOwn/deleteAny 同款决策）。运营特权只在下播侧：
     * 开播永远只认主播本人，所以不存在 startAny。
     */
    int stopAny(@Param("roomCode") String roomCode);

    /**
     * 广场分页的总数统计。与 selectPage 共用同一个 WHERE 片段 ——
     * 条件只能有一处定义，否则改了筛选只改一边，total 与 list 就会对不上
     * （前端显示“共 42 条”却只翻得出 30 条，且无任何报错）。
     */
    long countByQuery(RoomPageQuery query);

    /** 取一页房间，排序贴合 idx_status_online 索引（详见 XML 注释） */
    List<LiveRoom> selectPage(RoomPageQuery query);

    /**
     * 按内部主键计数（0 或 1），供跨域存在性校验（RoomQueryApi）。
     * 用 COUNT 而非 selectById 后判 null：调用方只要一个布尔，
     * 没必要把整行 14 列拖过网络与反序列化 —— 主键点查的 COUNT 只扫聚簇索引一条目。
     */
    long countById(@Param("roomId") Long roomId);

    /**
     * 统计"直播中"的房间数（0 或 1），供 RoomQueryApi.isLiving。
     * 与 countById 拆开：existsById 只问存在，isLiving 问存在且 status=1，
     * 两个语义两条语句，各自贴合调用方，不做"查出来再判状态"的多余往返。
     */
    long countLivingById(@Param("roomId") Long roomId);

    /**
     * 回写房间的当前竞拍拍品（RoomCommandApi.updateCurrentGoods 的落地）。
     * <p>
     * WHERE 带 status=1 守卫：只改直播中的房间。这是并发兜底 ——
     * 调用方虽已先校验 isLiving，但校验与回写之间房间可能被下播，
     * 带守卫的 UPDATE 命中 0 行即拒绝脏写，由返回行数让调用方回滚开拍事务。
     */
    int updateCurrentGoods(@Param("roomId") Long roomId, @Param("goodsId") Long goodsId);

    /**
     * 落锤后清空当前拍品（RoomCommandApi.clearCurrentGoods 的落地，1-6）。
     * <p>
     * WHERE 带 current_goods_id = #{goodsId} 守卫：第二段可能因重试而延迟执行，
     * 那时主播可能已开了下一件拍品，无条件置空会把正在拍的新拍品清掉。
     * 命中 0 行属正常（已换新拍品 / 房间不存在），调用方不得据此回滚成交。
     * <p>
     * 不带 status=1 守卫：下播不会清这一列，落锤顺手清掉更干净。
     */
    int clearCurrentGoods(@Param("roomId") Long roomId, @Param("goodsId") Long goodsId);

    /**
     * 按内部主键查对外房间号（RoomQueryApi.findRoomCodeById 的落地，3-3 平台同步用）。
     * 主键点查命中 0 或 1 行，查不到返回 null。
     */
    String selectRoomCodeById(@Param("roomId") Long roomId);

    /**
     * 平台进房事件累加累计观看人次（3-3 入站联动：RoomViewerEventListener 调用）。
     * <p>
     * 用 SQL 自增而不是"查出来 +1 再写回"：并发两个进房回调同时读到同一个旧值会丢一次计数。
     * 不带 status 守卫：按 roomCode 命中即加，房间不存在时命中 0 行，由调用方决定是否记日志。
     * update_time 由 DDL 的 ON UPDATE 自动刷新。
     */
    int incrementTotalViewCountByRoomCode(@Param("roomCode") String roomCode);
}
