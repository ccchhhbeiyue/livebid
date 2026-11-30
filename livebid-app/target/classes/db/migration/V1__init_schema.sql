-- ============================================================================
-- V1  直播竞拍系统初始 schema
--
-- 约定（本文件遵守，后续所有迁移脚本同样遵守）：
--   1. 字符集统一 utf8mb4（观众昵称含 emoji，MySQL 的 utf8 只有 3 字节，会存不下 4 字节字符）
--   2. 主键统一 BIGINT UNSIGNED：阶段4 引入雪花 ID 后 64 位整型不会溢出
--   3. 金额统一 DECIMAL(12,2)：禁止 FLOAT/DOUBLE，浮点无法精确表示 0.1，步长累加会产生判定误差
--   4. 时间统一 DATETIME(3)：DATETIME 不做时区隐式转换、无 2038 问题；(3) 毫秒精度用于
--      同秒大量出价的排序 tie-break 与端到端延迟埋点计算
--   5. 不建 FOREIGN KEY：分库后物理失效、级联检查带来额外锁开销、阻塞后续 DDL 演进。
--      参照完整性改由应用层校验 + 唯一索引兜底 + 定期对账保证
--   6. 所有列写 COMMENT：schema 即文档，评审时靠它判断字段用途与取值范围
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 用户账号
--    表名用 user_account 而非 user：user 在 MySQL 中是系统表名兼函数名，
--    虽然非严格保留字可以建，但在存储过程/视图解析中易产生歧义，规避掉成本更低。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS user_account
(
    user_id     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '用户ID',
    username    VARCHAR(64)     NOT NULL COMMENT '登录名',
    nickname    VARCHAR(64)     NOT NULL COMMENT '展示昵称，可为 emoji',
    password    VARCHAR(100)    NOT NULL COMMENT 'BCrypt 密文，长度 60，留余量',
    avatar      VARCHAR(255)    DEFAULT NULL COMMENT '头像URL',
    phone       VARCHAR(20)     DEFAULT NULL COMMENT '手机号',
    role        TINYINT         NOT NULL DEFAULT 0 COMMENT '角色 0观众 1商家 2运营',
    credit      INT             NOT NULL DEFAULT 100 COMMENT '出价信用分，恶意取消扣减，低于阈值禁止出价',
    status      TINYINT         NOT NULL DEFAULT 1 COMMENT '账号状态 0禁用 1正常',
    create_time DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    update_time DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (user_id),
    UNIQUE KEY uk_username (username) COMMENT '登录名唯一，注册幂等的DB兜底',
    KEY idx_role_status (role, status) COMMENT '商家列表按角色+状态筛选'
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='用户账号';

-- ---------------------------------------------------------------------------
-- 2. 直播间
--    本系统的核心聚合根。拍品必须挂在房间下，否则"实时广播"和"在线人数"无处承载。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS live_room
(
    room_id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '内部主键，永不出现在URL',
    room_code        VARCHAR(32)     NOT NULL COMMENT '对外房间号，防枚举/防业务量泄漏',
    anchor_id        BIGINT UNSIGNED NOT NULL COMMENT '主播(商家)用户ID',
    room_title       VARCHAR(128)    NOT NULL COMMENT '房间标题',
    cover_img        VARCHAR(255)    DEFAULT NULL COMMENT '封面图',
    stream_url       VARCHAR(255)    DEFAULT NULL COMMENT '视频流地址，预留平台接入',
    status           TINYINT         NOT NULL DEFAULT 0 COMMENT '0未开播 1直播中 2已结束',
    online_count     INT             NOT NULL DEFAULT 0 COMMENT '当前在线人数，由 Redis 定时回写',
    total_view_count INT             NOT NULL DEFAULT 0 COMMENT '累计观看人次',
    current_goods_id BIGINT UNSIGNED DEFAULT NULL COMMENT '正在竞拍的拍品ID，冗余列：进房首屏免联表',
    start_time       DATETIME(3)     DEFAULT NULL COMMENT '实际开播时间',
    end_time         DATETIME(3)     DEFAULT NULL COMMENT '实际下播时间',
    create_time      DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    update_time      DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (room_id),
    UNIQUE KEY uk_room_code (room_code) COMMENT '对外号唯一',
    KEY idx_anchor_status (anchor_id, status) COMMENT '主播查自己房间',
    KEY idx_status_online (status, online_count DESC) COMMENT '直播间广场按在线人数排序'
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='直播间';

-- ---------------------------------------------------------------------------
-- 3. 拍品
--    状态机是这一步的关键：新增 SETTTLING(2) 中间态，把"正在结算、拒绝出价"显式写进数据，
--    而不是靠代码里的隐式 if —— 隐式状态在并发下必然漏判。
--      0 NOT_STARTED 未开始
--      1 BIDDING     竞拍中，接受出价
--      2 SETTLING    结算中，已停止接受出价，正在确定成交价（并发落锤的互斥窗口）
--      3 SOLD        已成交，已生成订单
--      4 UNSOLD      已流拍，无人出价或全部出价非法
--      5 CANCELLED   已取消，商家主动下架
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS auction_goods
(
    goods_id           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '拍品ID',
    room_id            BIGINT UNSIGNED NOT NULL COMMENT '所属直播间ID',
    seller_id          BIGINT UNSIGNED NOT NULL COMMENT '商家用户ID，替代原 seller_name',
    goods_name         VARCHAR(128)    NOT NULL COMMENT '商品名称',
    goods_img          VARCHAR(255)    DEFAULT NULL COMMENT '主图URL',
    detail             TEXT COMMENT '图文详情',
    status             TINYINT         NOT NULL DEFAULT 0 COMMENT '0未开始 1竞拍中 2结算中 3已成交 4已流拍 5已取消',
    start_price        DECIMAL(12, 2)  NOT NULL COMMENT '起拍价',
    step_price         DECIMAL(12, 2)  NOT NULL COMMENT '加价幅度，出价必须 >= 当前价+步长',
    fixed_price        DECIMAL(12, 2)  DEFAULT NULL COMMENT '一口价，NULL 表示不支持一口价',
    current_price      DECIMAL(12, 2)  NOT NULL COMMENT '当前最高价冷快照，开拍时等于起拍价；竞拍中权威值在 Redis',
    top_user_id        BIGINT UNSIGNED DEFAULT NULL COMMENT '当前最高出价人，权威值在 Redis',
    top_bid_time       DATETIME(3)     DEFAULT NULL COMMENT '最新有效出价时间，防绝杀顺延的判定依据',
    bid_count          INT             NOT NULL DEFAULT 0 COMMENT '有效出价次数',
    -- 竞拍时长。创建拍品时只有"时长"是已知的，具体计时时刻要等主播点"开拍"才能算出，
    -- 所以 planned_* 为可空，由开拍动作写入。这个字段是"先算好时长、后定时间点"的体现。
    duration_seconds   INT             NOT NULL DEFAULT 300 COMMENT '竞拍时长(秒)，10分钟',
    planned_start_time DATETIME(3)     DEFAULT NULL COMMENT '计划开拍时间，开拍时写入且不再修改',
    planned_end_time   DATETIME(3)     DEFAULT NULL COMMENT '计划结束时间，开拍时写入且不再修改',
    actual_start_time  DATETIME(3)     DEFAULT NULL COMMENT '实际开拍时间',
    actual_end_time    DATETIME(3)     DEFAULT NULL COMMENT '实际落锤时间，防绝杀顺延后会晚于计划值',
    extend_count       INT             NOT NULL DEFAULT 0 COMMENT '顺延次数，用于复盘"是否被恶意狙击"',
    version            INT             NOT NULL DEFAULT 0 COMMENT '乐观锁版本，仅用于非出价路径(如取消)；出价路径走 Redis Lua 不用它',
    create_time        DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    update_time        DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (goods_id),
    KEY idx_room_status (room_id, status) COMMENT '进房拉取该房间拍品列表',
    KEY idx_status_planned_end (status, planned_end_time) COMMENT '延时落锤扫描待结算拍品',
    KEY idx_seller_status (seller_id, status) COMMENT '商家后台商品管理'
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='拍品';

-- ---------------------------------------------------------------------------
-- 4. 出价流水（原 AuctionOrder 的真实语义：一次出价一行，不是订单）
--    这张表存在的核心目的不是"给用户看历史"，而是 Redis 的灾难恢复路径：
--    缓存丢数据时，按 goods_id + server_time 重放 status=1 的行即可重建排名与当前价。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS bid_record
(
    record_id     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '流水ID',
    request_id    VARCHAR(64)     NOT NULL COMMENT '客户端幂等号，唯一索引是幂等的最后一道防线',
    goods_id      BIGINT UNSIGNED NOT NULL COMMENT '拍品ID',
    room_id       BIGINT UNSIGNED NOT NULL COMMENT '房间ID，冗余列避免每次回查拍品',
    user_id       BIGINT UNSIGNED NOT NULL COMMENT '出价人ID',
    bid_price     DECIMAL(12, 2)  NOT NULL COMMENT '本次出价金额',
    prev_price    DECIMAL(12, 2)  DEFAULT NULL COMMENT '出价前的最高价，使缓存重放可被逐条校验，可发现中间丢行',
    status        TINYINT         NOT NULL DEFAULT 1 COMMENT '1有效 0被拒。被拒也落库，用于分析洪峰特征与攻击行为',
    reject_reason VARCHAR(32)     DEFAULT NULL COMMENT '拒绝原因 PRICE_TOO_LOW/STEP_INVALID/STATUS_NOT_ALLOW/DUPLICATE',
    client_time   DATETIME(3)     DEFAULT NULL COMMENT '客户端发起时间，用于计算端到端延迟',
    server_time   DATETIME(3)     NOT NULL COMMENT '服务端受理时间，排序与重放基准',
    create_time   DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '落库时间',
    PRIMARY KEY (record_id),
    UNIQUE KEY uk_request_id (request_id) COMMENT '幂等DB兜底：Redis 主从切换丢 key 时靠它拒绝重复出价',
    KEY idx_goods_server_time (goods_id, server_time) COMMENT '缓存重放/出价流水倒序，毫秒精度保证顺序稳定',
    KEY idx_goods_price (goods_id, bid_price DESC) COMMENT '按价格取 TopN（Redis 不可用时的降级查询路径）',
    KEY idx_user (user_id, create_time) COMMENT '我的出价记录'
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='出价流水';

-- ---------------------------------------------------------------------------
-- 5. 成交订单（落锤之后才产生，一件拍品最多一个）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS auction_order
(
    order_id        BIGINT UNSIGNED NOT NULL COMMENT '订单号，雪花ID。不用自增：分库后必撞号，且自增号会泄漏业务量',
    goods_id        BIGINT UNSIGNED NOT NULL COMMENT '拍品ID',
    room_id         BIGINT UNSIGNED NOT NULL COMMENT '直播间ID',
    buyer_id        BIGINT UNSIGNED NOT NULL COMMENT '买受人，即落锤时的最高出价人',
    seller_id       BIGINT UNSIGNED NOT NULL COMMENT '卖家，从拍品快照带入',
    goods_name      VARCHAR(128)    NOT NULL COMMENT '商品名快照，订单必须能独立成立，不依赖商品表',
    deal_price      DECIMAL(12, 2)  NOT NULL COMMENT '成交价',
    status          TINYINT         NOT NULL DEFAULT 0 COMMENT '0待支付 1已支付 2已发货 3已完成 4买家取消 5超时关闭',
    final_bid_id    BIGINT UNSIGNED DEFAULT NULL COMMENT '决定成交的那笔出价流水ID，可追溯到具体一次出价',
    settle_time     DATETIME(3)     NOT NULL COMMENT '落锤时间',
    pay_expire_time DATETIME(3)     NOT NULL COMMENT '支付截止时间，延迟消息关单的依据',
    paid_time       DATETIME(3)     DEFAULT NULL COMMENT '支付时间',
    ship_time       DATETIME(3)     DEFAULT NULL COMMENT '发货时间',
    finish_time     DATETIME(3)     DEFAULT NULL COMMENT '完成时间',
    close_reason    VARCHAR(64)     DEFAULT NULL COMMENT '关闭原因',
    create_time     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    update_time     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (order_id),
    -- 本表最关键的一条约束：
    -- 即使状态机有 bug、延时消息重复投递、Redis 脑裂双主，DB 也会拒绝第二条成交记录。
    -- 并发正确性不能只指望代码——代码会改错，唯一索引不会。
    UNIQUE KEY uk_goods (goods_id) COMMENT '防二次成交的最终兜底',
    KEY idx_buyer_status (buyer_id, status) COMMENT '我的竞拍记录',
    KEY idx_seller_status (seller_id, status) COMMENT '商家待发货列表',
    KEY idx_status_expire (status, pay_expire_time) COMMENT '超时关单扫描'
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='成交订单';
