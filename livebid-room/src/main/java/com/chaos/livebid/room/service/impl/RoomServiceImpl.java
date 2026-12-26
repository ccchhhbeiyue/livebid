package com.chaos.livebid.room.service.impl;

import com.chaos.livebid.api.CurrentUser;
import com.chaos.livebid.api.CurrentUserApi;
import com.chaos.livebid.api.PlatformSyncApi;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.api.PageResult;
import com.chaos.livebid.common.exception.BusinessException;
import com.chaos.livebid.room.api.RoomResultCode;
import com.chaos.livebid.room.config.LiveStreamProperties;
import com.chaos.livebid.room.dto.RoomCreateRequest;
import com.chaos.livebid.room.dto.RoomPageQuery;
import com.chaos.livebid.room.entity.LiveRoom;
import com.chaos.livebid.room.mapper.LiveRoomMapper;
import com.chaos.livebid.room.service.RoomService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;

/**
 * 直播间业务实现。
 * <p>
 * 【已覆盖】创建 + 详情（r1），开播/下播状态机（r2）。
 * 归属与权限沿用 1-1/d 定下的模式：
 * 身份取自 CurrentUserApi（契约在 api、实现在 user、运行期由 app 装配），
 * anchorId 不信客户端自报，观众闸门统一 403/40300；
 * 归属守卫写进 SQL WHERE，rows=0 后点查归因。
 * <p>
 * 【运营特权边界（用户拍板）】强制下播任何房间（审核权），
 * 但开播永远只认主播本人 —— 与“运营可下架拍品、不可改别人拍品”同源。
 * <p>
 * 【刻意没做的事】下播前不检查“房内是否有拍品正在竞拍”：
 * 那需要 room 反查 auction（另一个跨域契约），且牵出“竞拍中的拍品随下播怎么办”
 * （自动流拍？强制结算？）—— 属于开拍/落锤链路（r5 与阶段1-3）的设计范围，
 * 先把状态机本身做对。
 */
@Slf4j
@Service
public class RoomServiceImpl implements RoomService {

    /**
     * 房间号字符集：数字 + 大写字母，剔除 0/O/1/I 四个易混字符。
     * 房间号会被口播、手输、截图传播，"0 还是 O"的歧义会直接变成客诉。
     * 剩 32 个字符，8 位组合数 32^8 ≈ 1.1 万亿，业务量内碰撞概率可忽略。
     */
    private static final char[] CODE_ALPHABET =
            "23456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray();

    private static final int CODE_LENGTH = 8;

    /**
     * 撞号重试上限。单次碰撞概率已在万亿分之一量级，连续三次碰撞
     * 意味着字符集耗尽或随机源坏了 —— 那不是重试能解决的，直接报 500。
     */
    private static final int CODE_MAX_ATTEMPTS = 3;

    /** 房间状态机常量：与 DDL 的 0未开播 1直播中 2已结束 一一对应，归因时不用裸数字 */
    private static final int STATUS_NOT_STARTED = 0;
    private static final int STATUS_LIVING = 1;
    private static final int STATUS_ENDED = 2;

    /**
     * 用 SecureRandom 而非 Random：房间号是对外可访问的入口标识，
     * Random 的种子可被推算（拿到几个连续房间号就能预测下一个），
     * 等于把"防枚举"的设计意图原地作废。SecureRandom 无此问题且此处无性能敏感。
     */
    private final SecureRandom random = new SecureRandom();

    private final LiveRoomMapper liveRoomMapper;
    private final CurrentUserApi currentUserApi;
    private final LiveStreamProperties liveStreamProperties;
    private final PlatformSyncApi platformSyncApi;

    /** 构造器注入 + final，理由同 AuctionGoodsServiceImpl */
    public RoomServiceImpl(LiveRoomMapper liveRoomMapper, CurrentUserApi currentUserApi,
                           LiveStreamProperties liveStreamProperties,
                           PlatformSyncApi platformSyncApi) {
        this.liveRoomMapper = liveRoomMapper;
        this.currentUserApi = currentUserApi;
        this.liveStreamProperties = liveStreamProperties;
        this.platformSyncApi = platformSyncApi;
    }

    @Override
    public String create(RoomCreateRequest request) {
        CurrentUser user = currentUserApi.require();
        requireNonAudience(user);

        LiveRoom room = request.toEntity();
        // 主播即当前登录人。与 goods 的 sellerId 同款修法：
        // DTO 里没有 anchorId 字段，身份在契约层面无法注入。
        room.setAnchorId(user.userId());

        for (int attempt = 1; attempt <= CODE_MAX_ATTEMPTS; attempt++) {
            room.setRoomCode(generateRoomCode());
            try {
                liveRoomMapper.insert(room);
                // 内部日志记 roomId + roomCode 的对应关系（排查时有用），
                // 对外只返回 roomCode。
                log.info("创建直播间 roomId={}, roomCode={}, anchorId={}, roomTitle={}",
                        room.getRoomId(), room.getRoomCode(), room.getAnchorId(), room.getRoomTitle());
                return room.getRoomCode();
            } catch (DuplicateKeyException e) {
                // uk_room_code 撞号。换新码重试即可，不需要也不应该回滚 ——
                // insert 失败本身就没有写入任何行。
                log.warn("房间号碰撞，重试 attempt={}, roomCode={}", attempt, room.getRoomCode());
            }
        }
        // 走到这里说明随机源或字符集出了问题，属于系统故障而非业务失败
        throw new BusinessException(CommonResultCode.INTERNAL_ERROR, "房间号生成冲突，请稍后重试");
    }

    @Override
    public LiveRoom getByRoomCode(String roomCode) {
        LiveRoom room = liveRoomMapper.selectByRoomCode(roomCode);
        if (room == null) {
            throw new BusinessException(RoomResultCode.ROOM_NOT_FOUND);
        }
        return room;
    }

    @Override
    public void start(String roomCode) {
        CurrentUser user = currentUserApi.require();
        requireNonAudience(user);

        // 归属与状态守卫都在 WHERE 里：并发双击“开播”只有一个请求命中，
        // 另一个 rows=0 走归因 —— 先写后查，无竞态（与 goods 的 update/delete 同款）。
        // 开播不设运营例外：不存在 startAny，运营也只能开自己名下的房间。
        // 流地址由平台统一分配：{webrtcBaseUrl}/{roomCode}，随开播一起写入（下播清空）。
        // 前端拿到房间详情的 streamUrl 后拼 /whip（推流）或 /whep（拉流）。
        // 推流成功与否由前端把握（先 WHIP 成功再调本接口），后端只管分配路径与状态。
        String streamUrl = liveStreamProperties.streamUrlFor(roomCode);
        int rows = liveRoomMapper.startByAnchor(roomCode, user.userId(), streamUrl);
        if (rows == 0) {
            throw diagnoseStartFailure(roomCode, user);
        }
        log.info("开播 roomCode={}, anchorId={}, streamUrl={}", roomCode, user.userId(), streamUrl);
        // 3-3 平台联动：异步执行、实现自身重试并吞异常，不阻塞也不影响开播响应（契约见 PlatformSyncApi）
        platformSyncApi.onRoomLiveStarted(roomCode);
    }

    @Override
    public void stop(String roomCode) {
        CurrentUser user = currentUserApi.require();
        requireNonAudience(user);

        // 与 goods 的 delete 同构：运营走不限归属的 stopAny（强制下播是审核权），
        // 其余角色只能下播自己的房间。角色判断在 service，SQL 本身不问角色。
        int rows = user.isOperator()
                ? liveRoomMapper.stopAny(roomCode)
                : liveRoomMapper.stopByAnchor(roomCode, user.userId());
        if (rows == 0) {
            throw diagnoseStopFailure(roomCode, user);
        }
        log.info("下播 roomCode={}, 操作人 userId={}, 是否运营强制={}",
                roomCode, user.userId(), user.isOperator());
        // 3-3 平台联动：同开播，异步不阻塞（运营强制下播也走这里）
        platformSyncApi.onRoomLiveStopped(roomCode);
    }

    /**
     * 开播失败归因。顺序：存在 → 归属 → 状态 ——
     * 归属先于状态：不是你的房间，不该让你知道它开到哪了（信息泄露，与 goods 同款）。
     * 先写后查无竞态：能走到这里说明 UPDATE 已判定失败，点查只是把失败翻译成人话。
     */
    private BusinessException diagnoseStartFailure(String roomCode, CurrentUser user) {
        LiveRoom room = liveRoomMapper.selectByRoomCode(roomCode);
        if (room == null) {
            return new BusinessException(RoomResultCode.ROOM_NOT_FOUND);
        }
        if (!room.getAnchorId().equals(user.userId())) {
            return new BusinessException(CommonResultCode.FORBIDDEN, "无权操作他人的直播间");
        }
        // 归属正确，失败必然是状态问题：能命中 startByAnchor 的只有 status=0
        if (room.getStatus() == STATUS_LIVING) {
            return new BusinessException(RoomResultCode.ROOM_ALREADY_LIVING);
        }
        return new BusinessException(RoomResultCode.ROOM_ALREADY_ENDED);
    }

    /** 下播失败归因。运营跳过归属判定（它本就能下播任何房间），剩下的失败只可能是状态 */
    private BusinessException diagnoseStopFailure(String roomCode, CurrentUser user) {
        LiveRoom room = liveRoomMapper.selectByRoomCode(roomCode);
        if (room == null) {
            return new BusinessException(RoomResultCode.ROOM_NOT_FOUND);
        }
        if (!user.isOperator() && !room.getAnchorId().equals(user.userId())) {
            return new BusinessException(CommonResultCode.FORBIDDEN, "无权限下播他人的直播间");
        }
        if (room.getStatus() == STATUS_NOT_STARTED) {
            return new BusinessException(RoomResultCode.ROOM_NOT_LIVING);
        }
        return new BusinessException(RoomResultCode.ROOM_ALREADY_ENDED);
    }

    @Override
    public PageResult<LiveRoom> page(RoomPageQuery query) {
        // count 为 0 短路，不发第二条 SQL；两种"空"的区分与一致性窗口的取舍
        // 与 goods 分页完全同款，理由见 AuctionGoodsServiceImpl#pageByRoom 注释。
        // 刻意不打日志：列表是高频读，SQL 已由 mybatis 的 log-impl 在开发期输出。
        long total = liveRoomMapper.countByQuery(query);
        if (total == 0) {
            return PageResult.empty(query);
        }
        return PageResult.of(liveRoomMapper.selectPage(query), total, query);
    }

    /** 生成 8 位随机房间号。碰撞兜底靠唯一索引 + 重试，不靠先查后插（有竞态） */
    private String generateRoomCode() {
        StringBuilder code = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            code.append(CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)]);
        }
        return code.toString();
    }

    /**
     * 观众禁写闸门。与 AuctionGoodsServiceImpl 里的同名方法是刻意接受的小重复：
     * 两个域的错误文案不同（"操作拍品"/"操作直播间"），抽公共方法要么文案归一要么传参，
     * 收益都薄。等第三个域出现同样需求时再考虑收敛到 api 层 —— 重复第三次才抽象，
     * 提前抽象是把猜测当需求。
     */
    private void requireNonAudience(CurrentUser user) {
        if (user.isAudience()) {
            throw new BusinessException(CommonResultCode.FORBIDDEN, "观众无权操作直播间");
        }
    }
}
