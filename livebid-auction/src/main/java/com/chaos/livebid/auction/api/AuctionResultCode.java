package com.chaos.livebid.auction.api;

import com.chaos.livebid.common.api.ResultCode;

/**
 * 竞拍域专属结果码。
 * <p>
 * 【为什么不把这些码加到 common 的 CommonResultCode 里】
 * 那样 common 就得知道"拍品"这个业务概念。common 是所有模块的底座，
 * 一旦开始装业务概念，就会膨胀成人人都依赖、谁都不敢动的巨型垃圾场。
 * 所以 common 只定义 {@link ResultCode} 契约与通用码，业务码留在业务模块里。
 * <p>
 * 【段位规则】前 3 位对齐 HTTP 状态，后 2 位是域内序号（见 ResultCode 的说明）。
 * 新增码时复用已有段位，不要自创：404xx 一律是"东西不存在"，409xx 一律是"状态冲突"。
 * <p>
 * 【序号分配是预留式的】
 * 阶段1-3 出价核心会往这里加 409xx（出价低于当前价、拍品已落锤）与 429xx（出价过于频繁）。
 * 现在就把已用的序号固定下来，后续插入不会引起既有码值变动 ——
 * 码值一旦发布给前端就不能改，改了等于悄悄破坏所有已经写好的前端分支判断。
 */
public enum AuctionResultCode implements ResultCode {

    // ===== 400xx 参数与前置条件 =====

    /**
     * 拍品字段取值不合法（跨字段规则，例如一口价低于起拍价）。
     * <p>
     * 单字段的格式/范围校验由 Bean Validation 注解负责，统一返回 CommonResultCode.BAD_REQUEST
     * 并带上具体字段名。这里只承接注解表达不了的规则。
     */
    GOODS_PARAM_INVALID(40001, "拍品参数不合法"),

    /**
     * 编辑请求缺少乐观锁版本号。
     * <p>
     * 单独给一个码而不是混进 409xx，是因为它的处理方式完全不同：
     * 版本冲突 → 前端提示"请刷新重试"；缺 version → 前端代码写错了，该修前端。
     * 把这两件事用同一个码表达，等于让前端无法区分"用户该重试"和"自己有 bug"。
     */
    GOODS_VERSION_REQUIRED(40002, "编辑拍品必须回传读取时的 version，请先获取详情再提交"),

    // ===== 404xx 资源不存在 =====

    GOODS_NOT_FOUND(40401, "拍品不存在或已被删除"),

    // ===== 409xx 状态冲突 =====

    /** 乐观锁失败：提交时携带的 version 已不是库里的最新值，说明期间有人改过 */
    GOODS_VERSION_CONFLICT(40901, "拍品已被他人修改，请刷新后重试"),

    /** 拍品已开拍（status != 0），不再允许编辑或删除 */
    GOODS_ALREADY_STARTED(40902, "拍品已进入竞拍流程，不可修改或删除"),

    /**
     * 开拍时房间不在直播中（r5）。
     * <p>
     * 用 409xx（状态冲突）而非 400xx：请求本身没错，错在"此刻房间的状态不允许开拍"。
     * 房间不存在也归到这里 —— 对主播是同一个动作（去检查房间），契约层已合并（isLiving）。
     */
    GOODS_ROOM_NOT_LIVING(40903, "直播间未在直播中，无法开拍"),

    /**
     * 开拍时房间已有别的拍品在竞拍（r5 互斥，用户拍板）。
     * current_goods_id 是单值，语义是"当前正在拍的这一个"；一次拍一个、落锤再拍下一个。
     */
    GOODS_ROOM_BUSY(40904, "直播间已有拍品正在竞拍，请等待其结束"),

    /**
     * 出价时拍品不在竞拍中（b2）。对应 Lua 的 CODE_STATUS_NOT_ALLOW：
     * 热态 key 不存在且 DB 未落锤——未开拍、已取消或热态丢失。用 409xx（状态冲突）而非 400xx：
     * 请求本身没错，错在"此刻拍品的状态不接受出价"。
     * <p>
     * <b>已落锤的拍品不再回这个码</b>：热态同样已被删，但 service 会按 DB status 改报 40906，
     * 否则用户看到的"还没开始"与事实相反（1-6）。
     */
    BID_NOT_IN_PROGRESS(40905, "拍品不在竞拍中，无法出价"),

    /**
     * 出价时本场已结束（b2）。两种来路：热态仍在但已过结束时刻（Lua 的 CODE_ENDED，
     * 包括首手窗口到期与重置周期走完）；或拍品已落锤——结算中/已成交/已流拍（1-6 起由 service 翻译）。
     */
    BID_ENDED(40906, "本场竞拍已结束，无法出价"),

    /**
     * 出价低于"当前价 + 加价幅度"（b2，对应 Lua 的 CODE_PRICE_TOO_LOW）。
     * 具体差额由 service 组装进 msg（"当前价已到 X 元"），这里只给默认文案。
     */
    BID_PRICE_TOO_LOW(40907, "出价必须高于当前价至少一个加价幅度"),

    /**
     * 重复的出价请求（b3）。同一个 requestId 已受理过：SETNX 快路径命中，
     * 或 DB uk_request_id 兜底命中。用 409xx（状态冲突）：请求本身没错，
     * 错在"这次出价已经被处理过了"。前端应把它当"已处理"而非"失败"——
     * 用户这次点击其实生效了（生效的是首次那一条）。
     */
    BID_DUPLICATE(40908, "重复的出价请求，已受理过");

    private final int code;
    private final String message;

    AuctionResultCode(int code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public int getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return message;
    }
}
