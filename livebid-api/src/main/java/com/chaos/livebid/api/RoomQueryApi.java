package com.chaos.livebid.api;

/**
 * 跨域契约：查询直播间。room 域实现，其他业务域注入使用。
 * <p>
 * 与 {@link CurrentUserApi} 同一个模式、反一个方向的应用：
 * auction 挂拍品时要验证"roomId 指向的房间真的存在"（本库刻意不建外键，
 * 参照完整性由应用层校验兜底），但 auction 不能依赖 room 域 ——
 * 契约立在 api（只依赖 common、零实现），room 提供实现，
 * 运行期由 app 的组件扫描装配，阶段4 一对一换 Feign Client。
 * <p>
 * 【为什么最初只有 existsById 一个方法】
 * 接口跟着真实调用方长（与 Mapper 同一个纪律）：1-2/r4 只需要存在性校验，
 * 就只暴露存在性；r5 开拍需要"房间是否直播中"，才加了 isLiving；
 * 3-3 平台同步要把内部的 roomId 换成对外 roomCode 送给平台，才加了 findRoomCodeById。
 * 契约每多一个方法，阶段4 拆服务时就多一个要走网络的远程调用面 —— 只加真实有人调的。
 * <p>
 * 【为什么入参是内部主键 roomId 而不是对外 roomCode】
 * auction_goods.room_id 列存的就是内部主键，出价、落锤、订单全链路
 * 在服务之间传递的都是 roomId（roomCode 只活在"人与前端"的边界上）。
 * 挂拍品时前端从房间详情里拿 roomId 回填 —— 详情响应含 roomId 是 r1 已验收的现状，
 * 是否要在 VO 化时对外收敛掉，留待阶段1-8 前端定型时统一决策。
 */
public interface RoomQueryApi {

    /**
     * 按内部主键判断房间是否存在。
     * <p>
     * 语义是"此刻存在"：房间可能在拍品挂上后被删/被关闭，
     * 本方法只负责挡住"挂到根本不存在的房间"这类孤儿数据，
     * 不承诺后续一致性 —— 房间生命周期的联动（如禁止往已结束的
     * 房间挂新拍品）是更细的业务规则，等出现真实需求再演进。
     */
    boolean existsById(Long roomId);

    /**
     * 判断房间此刻是否处于"直播中"（status=1）。
     * <p>
     * 与 existsById 分开而不是合并成"查状态返回枚举"：调用方（auction 开拍）只要一个是/否，
     * 把房间状态机的取值泄漏给别的域，等于让 auction 依赖 room 的状态定义 ——
     * 契约只暴露调用方真正需要的最小语义。房间不存在时同样返回 false：
     * 开拍前置里"没这个房间"与"房间没开播"对主播是同一个动作（去检查房间），不必区分。
     */
    boolean isLiving(Long roomId);

    /**
     * 按内部主键查对外房间号（3-3 平台同步用：平台侧直播间引用用 roomCode 作外部 ID）。
     * <p>
     * 房间不存在（或 roomId 为 null）返回 null —— 失败方向与另外两个方法一致：
     * "查不到就当没有"，由调用方决定跳过还是报错，契约本身不抛业务异常。
     */
    String findRoomCodeById(Long roomId);
}
