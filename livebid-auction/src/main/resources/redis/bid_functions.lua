#!lua name=livebid

-- ==========================================================================
-- 出价函数库（阶段1-3 出价核心）
--
-- 【为什么以 FUNCTION 常驻，而不是 EVALSHA】
-- FUNCTION LOAD 加载的函数库随 RDB/AOF 持久化、随主从复制传播：Redis 重启、
-- 故障转移到新主之后它依然在。EVALSHA 的脚本缓存只活在内存里，重启即失、
-- 切主可能没有，得靠 SCRIPT LOAD 重灌或 EVAL 兜底。出价校验是竞拍命脉，
-- 必须"常驻不掉"，所以这里用 register_function 注册成库函数，Java 侧 FCALL 调用。
--
-- 【金额一律用"分"的整数比较】
-- Lua 的 number 是 IEEE754 double，直接用"元"做 bid >= price + step 会在边界
-- 误判（0.1 + 0.2 ≠ 0.3）。整数分在 2^53 内被 double 精确表示，零误差。
-- DB 侧仍是 DECIMAL(12,2)，只在进入 Redis/Lua 的边界把元换算成分。
--
-- 【竞拍热态的权威来源】
-- 拍品的 price / step / endMillis 等热态字段存在一个 hash 里，由"开拍"动作写入
-- （b2 落地），是竞拍进行中的权威值。出价校验只读这个 hash，不接受调用方传 step/
-- endTime——那会与价格校验脱钩、且可被篡改。客户端一次出价只提供：金额、人、时刻。
--
-- 【防绝杀顺延（b6）】
-- 最后几秒的出价若到点就结束，出价者即"绝杀"成功、其余人来不及反应。这里做软结束：
-- 出价被接受且距结束不足 protectMillis 时，把 endMillis 推到 now + protectMillis。
-- 两个参数同样存在热态里由 Lua 自己读（不接受调用方传），与 step 同理——
-- 客户端能传就能无限续命。
-- 封顶用 maxEndMillis（= 原始结束时刻 + 最大顺延）：两人轮流出价会让拍卖永不结束，
-- 到顶后 endMillis 不再变化。
-- 顺延判断必须放在"已过期"判定之后：反了的话，一个已结束的拍品会被迟到的出价复活。
--
-- 【实时排名（1-4）】
-- 每次成功出价同步写 ZSet：member = 出价人，score = 出价金额（分）。
-- 必须与价格推进在同一个原子操作里完成——若由 Java 侧"先 FCALL 再 ZADD"，
-- 两个请求之间会被插队，出现"价格更高的人排在后面"的错位排名。
-- 【为什么 score 只放价格、不编码时间】double 精确整数上限 2^53 ≈ 9e15，
-- 而 价格(分,可达 1e12) × 时间(毫秒,1e12) 远超这个界，双维度编码必然丢精度。
-- 本系统不需要：加价校验要求 bid >= price + step，价格严格递增，
-- 所以后出价者永远追不平别人的价格，不同用户的最高出价不可能相同 —— ZSet 天然无并列。
-- 【为什么 member 是 userId】ZADD 对已存在的 member 是覆盖 score，
-- 配合"价格严格递增"正好实现"同一用户只保留最高出价"，不必在 Java 侧先查再判。
--
-- 【名次为什么由 Lua 一并返回（1-5）】
-- 推送排名增量 diff 需要"出价前后名次"，而这两个值只有在同一个原子操作里读才可信：
-- Java 侧先 FCALL 再 ZREVRANK，中间会被别的出价插队，算出的变化区间就会把不该动的人算进来。
-- 多两次 ZREVRANK 的代价远小于在出价热路径上补两次网络往返。
--
-- 【落锤结算为什么也在这个库里（1-6）】
-- 落锤要回答"现在能不能冻结这件拍品"，出价要回答"现在还能不能出价"。
-- 两个判定若分处 Java 与 Lua，中间必然有窗口：落锤任务读到"未到期"准备放行，
-- 出价同时被接受 —— 一货卖两人。所以 settle 与 bid 必须同处一个函数库，
-- 共享 Redis 单线程的串行化保证：settle 一旦判定到期就当场删掉热态键，
-- 此后迟到的出价拿到 REJECT_STATUS_NOT_ALLOW，不需要出价函数改一行。
-- ==========================================================================

-- 返回码。0 为成功；非 0 为拒绝，与 bid_record.reject_reason 的字符串一一对应，
-- 由 Java 侧翻译成结果码（保持 Lua 只返回紧凑整数，语义映射留在 Java）。
local OK                      = 0
local REJECT_STATUS_NOT_ALLOW = 1  -- 拍品不在竞拍中（热态 key 不存在）
local REJECT_ENDED            = 2  -- 已过计划结束时间
local REJECT_PRICE_TOO_LOW    = 3  -- 出价 < 当前价 + 步长

-- 落锤返回码。刻意从 20 起跳而不是复用 0/1/2：
-- 两个函数共用一个常量池，若落锤成功也叫 0，读代码的人会误以为它与出价成功同义。
local SETTLE_OK        = 20  -- 已到期并冻结，返回结算快照
local SETTLE_NOT_DUE   = 21  -- 未到期（可能被防绝杀顺延推后），回带当前 endMillis
local SETTLE_NOT_FOUND = 22  -- 热态不存在或字段残缺，无法判定

-- KEYS[1] = 拍品竞拍热态 hash：bid:goods:{goodsId}
-- KEYS[2] = 出价排名 ZSet：bid:rank:{goodsId}
-- ARGV[1] = bidFen     本次出价金额（分，整数字符串）
-- ARGV[2] = userId     出价人 ID
-- ARGV[3] = nowMillis  服务端受理时刻（epoch 毫秒）
--
-- 返回数组（FCALL 以 MULTI 取回）：
--   成功 { OK, prevPriceFen, newPriceFen, newCount, nowMillis, endMillis, prevRank, newRank }
--        endMillis 为顺延后的结束时刻（未顺延则等于原值），供前端刷新倒计时。
--        prevRank/newRank 是出价人在本次出价前后的名次（1 起），供 1-5 算排名增量 diff。
--   拒绝 { rejectCode, currentPriceFen }   currentPriceFen 供 Java 组装"当前价 X"的提示
local function bid(keys, args)
    local key = keys[1]
    local rankKey = keys[2]

    -- 热态 key 不存在 = 拍品没在竞拍（未开拍 / 已落锤清理）。
    -- 这是"状态不允许出价"，不是参数错误。
    if redis.call('EXISTS', key) == 0 then
        return { REJECT_STATUS_NOT_ALLOW, 0 }
    end

    local priceFen  = tonumber(redis.call('HGET', key, 'price'))
    local stepFen   = tonumber(redis.call('HGET', key, 'step'))
    local endMillis = tonumber(redis.call('HGET', key, 'endMillis'))
    -- 缺失时当 0 = 不顺延。老热态（b6 之前播种的）与启动自测的临时键都不带这两个字段，
    -- 用 or 0 兜底而不是报错：否则升级 Lua 会让正在竞拍的拍品突然不可出价。
    local protectMillis = tonumber(redis.call('HGET', key, 'protectMillis')) or 0
    local maxEndMillis  = tonumber(redis.call('HGET', key, 'maxEndMillis')) or 0

    local bidFen    = tonumber(args[1])
    local userId    = args[2]
    local nowMillis = tonumber(args[3])

    -- 时间窗口：过了计划结束时间的出价一律拒。
    -- 注意这个判定必须在顺延逻辑之前——已结束的拍品不能被迟到的出价复活。
    if nowMillis > endMillis then
        return { REJECT_ENDED, priceFen }
    end

    -- 加价校验：必须 >= 当前价 + 步长。整数分比较，无浮点误差。
    if bidFen < priceFen + stepFen then
        return { REJECT_PRICE_TOO_LOW, priceFen }
    end

    -- 校验通过，原子推进热态。整个函数在 Redis 单线程内一次执行完，
    -- 并发的多个出价被天然串行化，不会出现两个"当前最高价"。
    -- priceFen 是本次出价前读到的旧价，作为 prev 一并返回：它是 bid_record 链式校验的锚点，
    -- 只有在同一个原子操作里读到的旧价才可信 —— Java 侧"先 HGET 再 FCALL"之间会被别人插价。
    local prevFen = priceFen
    -- 出价前的名次。必须在 ZADD 之前读，否则读到的就是出价后的名次。
    -- ZREVRANK 对不在榜的成员返回 nil（Lua 里是 false），用 -1 表示"原本不在榜"。
    -- 不能直接返回 nil：Lua 数组里的 nil 会让返回数组在此处截断，后面的元素全丢。
    -- ★ +1 不可省：ZREVRANK 从 0 起，而对外的名次从 1 起。
    --   实测踩过：这里漏掉 +1 时 prevRank 比真实名次小 1，算出的 diff 区间右端会少一位，
    --   表现为"第 2 名升到第 1 名"只推了 [1,1]，被挤下去的人在前端凭空消失。
    local prevRankRaw = redis.call('ZREVRANK', rankKey, userId)
    local prevRank = (prevRankRaw and prevRankRaw + 1) or -1
    local newCount = redis.call('HINCRBY', key, 'count', 1)
    redis.call('HSET', key,
        'price', bidFen,
        'topUserId', userId,
        'topBidTimeMillis', nowMillis)
    -- 实时排名：与价格推进同处一个原子操作。score 单位是分，与 price 同口径。
    redis.call('ZADD', rankKey, bidFen, userId)
    -- 出价后的名次。ZADD 刚写过，出价人必然在榜，所以不会是 nil；
    -- +1 是因为 ZREVRANK 从 0 起，而对外的名次从 1 起。
    local newRank = redis.call('ZREVRANK', rankKey, userId) + 1

    -- 防绝杀顺延：仅当距结束不足保护窗口时生效，且不越过 maxEndMillis 封顶。
    -- endMillis >= nowMillis 已被上面的过期判定保证，所以相减不会得到负数。
    -- 封顶后的 candidate 若不大于原 endMillis（已到顶），则不再顺延。
    local newEnd = endMillis
    if protectMillis > 0 and (endMillis - nowMillis) < protectMillis then
        local candidate = nowMillis + protectMillis
        if candidate > maxEndMillis then
            candidate = maxEndMillis
        end
        if candidate > endMillis then
            newEnd = candidate
            redis.call('HSET', key, 'endMillis', newEnd)
            -- 顺延次数 +1（1-6）：落锤时回写 auction_goods.extend_count，用于复盘"是否被恶意狙击"。
            -- 只能在这里计数 —— 只有 Lua 知道顺延真的生效了；事后用时长推算会把"到顶未顺延"
            -- 与"顺延了"混为一谈。老热态没有这个字段，HINCRBY 从 0 起算，不会报错。
            redis.call('HINCRBY', key, 'extendCount', 1)
        end
    end

    return { OK, prevFen, bidFen, newCount, nowMillis, newEnd, prevRank, newRank }
end

-- ==========================================================================
-- 落锤结算（1-6）
-- KEYS[1] = 拍品竞拍热态 hash：bid:goods:{goodsId}
-- KEYS[2] = 出价排名 ZSet：bid:rank:{goodsId}
-- ARGV[1] = nowMillis       判定时刻（epoch 毫秒）。必须与出价用同一时钟源，
--                           否则会出现"出价认为未过期、落锤认为已到期"的边界错位。
-- ARGV[2] = rankTtlSeconds  排名键保留秒数，<=0 表示不设过期。
--
-- 返回（FCALL 以 MULTI 取回）：
--   { SETTLE_OK, priceFen, topUserId, count, topBidTimeMillis, extendCount }
--   { SETTLE_NOT_DUE, endMillis }
--   { SETTLE_NOT_FOUND }
--
-- 【边界取值为什么是 >= 而不是 >】
-- 出价是 nowMillis > endMillis 才拒，落锤取 nowMillis >= endMillis 即冻结，两者互补。
-- 同一毫秒里谁先执行谁赢，而 Redis 单线程保证它们不会真正并发。
--
-- 【为什么删热态键就是"冻结"】
-- 出价函数的第一件事是 EXISTS 热态键，不存在即 REJECT_STATUS_NOT_ALLOW。
-- 所以删除本身就是"不再接受出价"，不需要往热态里加一个"已结算"标记字段
-- —— 多一个字段就多一处出价函数与落锤函数都要读、都可能漏读的隐式约定。
--
-- 【为什么无人出价时 topUserId 返回空串而不是 nil】
-- Lua 数组里的 nil 会让返回数组在此处截断，后面的元素全丢（与 prevRank 同一个坑）。
-- 空串在 Java 侧翻译成 null，语义仍是"没有最高出价人"。
--
-- 【为什么排名键只设过期、不删】
-- 落锤后前端还要展示最终榜单。设过期而不是永久保留，是因为每个拍品的 ZSet
-- 都会留下一份，不设过期就是按"历史拍品总数"线性增长的内存泄漏。
-- 过期时间由 Java 传入而不是写死在 Lua：它是运维参数（改配置即可），
-- 不是竞拍规则 —— 与顺延参数那种"能传就能无限续命"的平台规则性质不同。
-- ==========================================================================
local function settle(keys, args)
    local key = keys[1]
    local rankKey = keys[2]

    if redis.call('EXISTS', key) == 0 then
        return { SETTLE_NOT_FOUND }
    end

    local endMillis = tonumber(redis.call('HGET', key, 'endMillis'))
    if not endMillis then
        -- 热态在、endMillis 却不在：字段被外部破坏，落锤无法判定到期。
        -- 当作"热态不可用"交给 Java 走 bid_record 兜底，而不是在这里猜一个时刻。
        return { SETTLE_NOT_FOUND }
    end

    local nowMillis = tonumber(args[1])
    if nowMillis < endMillis then
        -- 还没到期。最常见的原因是防绝杀顺延把 endMillis 推后了，
        -- 而 DB 的 planned_end_time 不回写，扫描器仍会扫到它 —— 所以这里必须回带 endMillis，
        -- 让调用方知道"它不是没扫到，是真的还没到"。
        return { SETTLE_NOT_DUE, endMillis }
    end

    local priceFen         = tonumber(redis.call('HGET', key, 'price')) or 0
    local topUserId        = redis.call('HGET', key, 'topUserId') or ''
    local count            = tonumber(redis.call('HGET', key, 'count')) or 0
    local topBidTimeMillis = tonumber(redis.call('HGET', key, 'topBidTimeMillis')) or 0
    local extendCount      = tonumber(redis.call('HGET', key, 'extendCount')) or 0

    -- 冻结：删掉热态键。判定与冻结在同一个原子操作里，中间没有任何窗口。
    redis.call('DEL', key)

    local rankTtl = tonumber(args[2]) or 0
    if rankTtl > 0 then
        redis.call('EXPIRE', rankKey, rankTtl)
    end

    return { SETTLE_OK, priceFen, topUserId, count, topBidTimeMillis, extendCount }
end

redis.register_function {
    function_name = 'bid',
    callback = bid
    -- 不声明 flags：默认即"允许写"。缺省不设 no-writes，Redis 会自动拒绝在从库执行；
    -- 不设 allow-oom，内存满时拒绝写入——都是我们要的默认安全行为。
}

redis.register_function {
    function_name = 'settle',
    callback = settle
}
