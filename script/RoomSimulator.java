import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 阶段 2-4 观众模拟器：用虚拟线程模拟大量观众进房、看直播、抢着出价。
 *
 * <p>【为什么是 JDK 单文件 + 虚拟线程，与 BidConcurrencyStress/WsProbe 同路数】
 * 压测客户端如果自己成了瓶颈，量出来的数字就没有意义。JDK 自带 HttpClient + WebSocket，
 * 零第三方依赖，一个文件 {@code java RoomSimulator.java} 直接跑；
 * 每条 WS 连接、每个出价观众都是一个虚拟线程，开几百个连接只花 KB 级内存，
 * 不会出现"客户端线程先耗尽"的假瓶颈。
 *
 * <p>【两种模式】
 * <ul>
 *   <li>{@code fanout}：先建 N 条 WebSocket 观众连接，再用一个令牌连续出 K 手有效价，
 *       验证"每一次有效出价的事件都送到了每一条连接"。测的是房间广播扇出的完整性；</li>
 *   <li>{@code simulate}：N 条观众连接里挑 M 个当出价者（模拟器自己并发注册+登录拿令牌），
 *       按给定节奏持续出价 {@code durationMs}，同时所有连接收事件。
 *       测的是真实混合流量下出价接口、Redis Lua、流水落库、WS 扇出整条链路的表现。</li>
 * </ul>
 *
 * <p>【为什么出价者用"共享递增价格"】
 * 每个出价先对共享的 {@code nextFen} 自增一个步长再发出，所以所有请求金额互不相同、
 * 大致递增——最接近"一群人看到当前价后抢着往上加"。乱序到达时高价先到、低价后到会被
 * Lua 以 40907 拒掉，这正好把并发出价的真实拒绝分布也测出来，而不是造一个全是成功价的假象。
 *
 * <p>【为什么事件判断只用 contains 不做 JSON 解析】
 * 单条消息的 {@code "type"} 是固定形状（服务端 Jackson 紧凑序列化，无空格），
 * 200 条连接每秒几万条消息时，每条都做一次 JSON 解析会把客户端 CPU 烧光；
 * 这里只需要区分 connected / bid / settle / pong 四种消息，字符串匹配最快也够用。
 *
 * <p>【为什么结果只打一行 ASCII key=value】
 * PowerShell 捕获子进程 stdout 时按控制台代码页解码，中文会毁掉（WsProbe 的老经验）。
 * 本程序全部输出纯 ASCII 键值，由外层 PowerShell 解析后做断言与中文播报。
 *
 * <p>用法：
 * <pre>
 *   java RoomSimulator.java fanout &lt;httpBase&gt; &lt;wsBase&gt; &lt;roomId&gt; &lt;goodsId&gt;
 *        &lt;viewers&gt; &lt;bids&gt; &lt;token&gt; &lt;startPriceFen&gt; &lt;stepFen&gt;
 *   java RoomSimulator.java simulate &lt;httpBase&gt; &lt;wsBase&gt; &lt;roomId&gt; &lt;goodsId&gt;
 *        &lt;viewers&gt; &lt;bidders&gt; &lt;durationMs&gt; &lt;bidIntervalMs&gt;
 *        &lt;startPriceFen&gt; &lt;stepFen&gt; &lt;userPrefix&gt; &lt;password&gt;
 * </pre>
 */
public class RoomSimulator {

    /** 与 CommonResultCode/ResultCode 对齐：成功码 */
    private static final int CODE_OK = 20000;
    /** 出价被拒：不够一个加价幅度（并发抢价里最常见的正常拒绝） */
    private static final int CODE_PRICE_TOO_LOW = 40907;
    /** 出价被拒：requestId 重复（本程序每次生成新 UUID，正常不会出现） */
    private static final int CODE_DUPLICATE = 40908;

    private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*(-?\\d+)");
    private static final Pattern ACCESS_TOKEN = Pattern.compile("\"accessToken\"\\s*:\\s*\"([^\"]+)\"");
    /** 建连失败只给前 3 条打完整堆栈，避免成片失败时刷屏。 */
    private static final AtomicInteger failStackPrinted = new AtomicInteger();
    /**
     * 单个观众建连最多尝试几次（含首次）。
     * <p>JDK 21 HttpClient(Windows) 在成百上千条连接同一瞬间发起时，偶发「首连失败 →
     * 同 channel 重试仍失败」的 ConnectException（纯 HTTP 也复现，与 WS/服务端无关，
     * 裸 TCP 1000 并发实测 100% 成功）。客户端这边用全新连接重试兜底，
     * 重试次数如实计入 connectRetries 输出，不掩盖。
     */
    private static final int MAX_CONNECT_ATTEMPTS = 3;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            usage();
            System.exit(2);
        }
        switch (args[0]) {
            case "fanout" -> {
                if (args.length < 10) {
                    usage();
                    System.exit(2);
                }
                runFanout(args);
            }
            case "simulate" -> {
                if (args.length < 13) {
                    usage();
                    System.exit(2);
                }
                runSimulate(args);
            }
            default -> {
                usage();
                System.exit(2);
            }
        }
    }

    private static void usage() {
        System.err.println("用法:");
        System.err.println("  java RoomSimulator.java fanout <httpBase> <wsBase> <roomId> <goodsId> "
                + "<viewers> <bids> <token> <startPriceFen> <stepFen>");
        System.err.println("  java RoomSimulator.java simulate <httpBase> <wsBase> <roomId> <goodsId> "
                + "<viewers> <bidders> <durationMs> <bidIntervalMs> <startPriceFen> <stepFen> <userPrefix> <password>");
    }

    // ------------------------------------------------------------------ fanout

    /**
     * 扇出验证：N 条 WS 连接就绪后依次出 K 手有效价，统计每条连接收到多少条 bid 事件。
     * <p>
     * 不并发出价：这个场景只验"推没推到每一条连接"，串行出价让事件数可精确对账
     * （期望 = 成功出价次数 × 在线连接数），避免把并发拒单搅进来。
     */
    private static void runFanout(String[] args) throws Exception {
        String httpBase = args[1];
        String wsBase = args[2];
        long roomId = Long.parseLong(args[3]);
        long goodsId = Long.parseLong(args[4]);
        int viewers = Integer.parseInt(args[5]);
        int bids = Integer.parseInt(args[6]);
        String token = args[7];
        long startPriceFen = Long.parseLong(args[8]);
        long stepFen = Long.parseLong(args[9]);

        HttpClient client = newHttpClient();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            // 1. 建连并等 connected：connected 是服务端 register 完成后才发出的，
            //    收到它才说明"此刻这条连接已经在房间的会话集合里"，后续出价才会被推到它。
            List<Viewer> list = connectAll(client, wsBase, roomId, viewers, executor);
            int connected = waitConnected(list, 15_000);
            printConnectErrors("fanout", list, connected);
            List<Long> connectLats = connectLatencies(list);

            // 2. 串行出 K 手有效价（价格严格递增，正常每手都应 accepted）
            AtomicLong nextFen = new AtomicLong(startPriceFen);
            int accepted = 0;
            List<Long> bidLats = new ArrayList<>(bids);
            for (int j = 0; j < bids; j++) {
                long askFen = nextFen.addAndGet(stepFen);
                long t0 = System.nanoTime();
                HttpResponse<String> resp = sendBid(client, httpBase, goodsId, token, askFen,
                        UUID.randomUUID().toString());
                bidLats.add((System.nanoTime() - t0) / 1_000_000L);
                if (resp != null && resp.statusCode() < 500 && parseCode(resp.body()) == CODE_OK) {
                    accepted++;
                }
                Thread.sleep(30);
            }

            // 3. 等推送收尾：HTTP 已返回不代表每一条 WS 连接都消费完了
            Thread.sleep(2000);

            long totalEvents = 0;
            int minEvents = Integer.MAX_VALUE;
            int zeroConns = 0;
            int errorEvents = 0;
            for (Viewer v : list) {
                int n = v.bidEvents.get();
                totalEvents += n;
                minEvents = Math.min(minEvents, n);
                if (n == 0) {
                    zeroConns++;
                }
                errorEvents += v.errorEvents.get();
            }
            if (list.isEmpty()) {
                minEvents = 0;
            }
            long expected = (long) accepted * connected;

            closeAll(list, executor);

            Collections.sort(bidLats);
            System.out.println("SIM mode=fanout"
                    + " viewers=" + viewers
                    + " connected=" + connected
                    + " connectFailed=" + (viewers - connected)
                    + " connectRetries=" + connectRetries(list)
                    + " connectP50Ms=" + percentile(connectLats, 0.50)
                    + " connectP99Ms=" + percentile(connectLats, 0.99)
                    + " bids=" + bids
                    + " accepted=" + accepted
                    + " bidP50Ms=" + percentile(bidLats, 0.50)
                    + " totalBidEvents=" + totalEvents
                    + " expectedBidEvents=" + expected
                    + " deliveredPct=" + pct(totalEvents, expected)
                    + " minEventsPerConn=" + minEvents
                    + " zeroEventConns=" + zeroConns
                    + " errorEvents=" + errorEvents);
        }
    }

    // ---------------------------------------------------------------- simulate

    /**
     * 混合压测：N 条 WS 观众连接 + M 个出价者持续出价。
     * <p>
     * 出价者账户的注册/登录放在压测窗口之外（BCrypt 很吃 CPU，算进去会把延迟分位搅脏）；
     * 连接建立也在窗口之外完成，闸门一次放行后才开始计时——所有出价线程同一起跑线。
     */
    private static void runSimulate(String[] args) throws Exception {
        String httpBase = args[1];
        String wsBase = args[2];
        long roomId = Long.parseLong(args[3]);
        long goodsId = Long.parseLong(args[4]);
        int viewers = Integer.parseInt(args[5]);
        int bidders = Integer.parseInt(args[6]);
        long durationMs = Long.parseLong(args[7]);
        long bidIntervalMs = Long.parseLong(args[8]);
        long startPriceFen = Long.parseLong(args[9]);
        long stepFen = Long.parseLong(args[10]);
        String userPrefix = args[11];
        String password = args[12];

        if (bidders > viewers) {
            System.err.println("ERROR bidders 不能大于 viewers");
            System.exit(2);
        }

        HttpClient client = newHttpClient();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            // 1. 准备出价账号：并发注册 + 登录，拿 M 个观众令牌
            long prepareStart = System.nanoTime();
            List<Future<String>> tokenFutures = new ArrayList<>(bidders);
            for (int i = 0; i < bidders; i++) {
                final String username = userPrefix + "v" + i;
                tokenFutures.add(executor.submit(() -> prepareAccount(client, httpBase, username, password)));
            }
            List<String> tokens = new ArrayList<>(bidders);
            int prepareFail = 0;
            for (Future<String> f : tokenFutures) {
                try {
                    String t = f.get();
                    if (t != null) {
                        tokens.add(t);
                    } else {
                        prepareFail++;
                    }
                } catch (Exception e) {
                    prepareFail++;
                }
            }
            long prepareMs = (System.nanoTime() - prepareStart) / 1_000_000L;
            System.out.println("PROGRESS mode=simulate accounts=" + tokens.size()
                    + " prepareFail=" + prepareFail + " prepareMs=" + prepareMs);
            if (prepareFail > 0 || tokens.size() < bidders) {
                System.out.println("SIM mode=simulate error=prepare_failed prepareFail=" + prepareFail);
                System.exit(1);
            }

            // 2. 建 N 条观众 WS 连接（服务端不校验身份，匿名即可）
            List<Viewer> list = connectAll(client, wsBase, roomId, viewers, executor);
            int connected = waitConnected(list, 20_000);
            printConnectErrors("simulate", list, connected);
            List<Long> connectLats = connectLatencies(list);
            System.out.println("PROGRESS mode=simulate connected=" + connected
                    + " of " + viewers + " accounts=" + tokens.size());

            // 3. 压力窗口：所有出价线程在闸门上等，主线程一次放行
            CountDownLatch gate = new CountDownLatch(1);
            AtomicLong nextFen = new AtomicLong(startPriceFen);
            AtomicInteger accepted = new AtomicInteger();
            AtomicInteger low = new AtomicInteger();
            AtomicInteger dup = new AtomicInteger();
            AtomicInteger other = new AtomicInteger();
            AtomicInteger http5xx = new AtomicInteger();
            AtomicInteger exc = new AtomicInteger();
            ConcurrentLinkedQueue<Long> latQueue = new ConcurrentLinkedQueue<>();

            long intervalNanos = TimeUnit.MILLISECONDS.toNanos(bidIntervalMs);
            List<Future<?>> futures = new ArrayList<>(bidders);
            for (int i = 0; i < bidders; i++) {
                final String token = tokens.get(i);
                // 错峰起步：把 M 个出价者的第一手均匀摊在一个 interval 里，
                // 否则所有线程同时开火，压力形态会退化成"每 interval 一次小尖峰"。
                final long initialDelayMs = bidIntervalMs * i / bidders;
                futures.add(executor.submit(() -> {
                    try {
                        gate.await();
                        if (initialDelayMs > 0) {
                            Thread.sleep(initialDelayMs);
                        }
                        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(durationMs);
                        while (System.nanoTime() < deadline) {
                            long roundStart = System.nanoTime();
                            long askFen = nextFen.addAndGet(stepFen);
                            long t0 = System.nanoTime();
                            HttpResponse<String> resp = sendBid(client, httpBase, goodsId, token, askFen,
                                    UUID.randomUUID().toString());
                            latQueue.add((System.nanoTime() - t0) / 1_000_000L);
                            if (resp == null) {
                                exc.incrementAndGet();
                            } else if (resp.statusCode() >= 500) {
                                http5xx.incrementAndGet();
                            } else {
                                int code = parseCode(resp.body());
                                if (code == CODE_OK) {
                                    accepted.incrementAndGet();
                                } else if (code == CODE_PRICE_TOO_LOW) {
                                    low.incrementAndGet();
                                } else if (code == CODE_DUPLICATE) {
                                    dup.incrementAndGet();
                                } else {
                                    other.incrementAndGet();
                                }
                            }
                            // 闭环节奏：本手耗时从间隔里扣掉，避免慢响应时睡得比预期多
                            long remaining = intervalNanos - (System.nanoTime() - roundStart);
                            if (remaining > 0) {
                                Thread.sleep(Duration.ofNanos(remaining));
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (Exception e) {
                        exc.incrementAndGet();
                    }
                }));
            }
            long wallStart = System.nanoTime();
            gate.countDown();
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception e) {
                    exc.incrementAndGet();
                }
            }
            long elapsedMs = (System.nanoTime() - wallStart) / 1_000_000L;

            // 4. 等事件推送收尾（WS 广播异步于 HTTP 响应）
            Thread.sleep(2000);

            long received = 0;
            long settleEvents = 0;
            int minPerConn = Integer.MAX_VALUE;
            int zeroConns = 0;
            int errorEvents = 0;
            for (Viewer v : list) {
                int n = v.bidEvents.get();
                received += n;
                settleEvents += v.settleEvents.get();
                minPerConn = Math.min(minPerConn, n);
                if (n == 0) {
                    zeroConns++;
                }
                errorEvents += v.errorEvents.get();
            }
            if (list.isEmpty()) {
                minPerConn = 0;
            }
            long expected = (long) accepted.get() * connected;

            closeAll(list, executor);

            List<Long> lats = new ArrayList<>(latQueue);
            Collections.sort(lats);
            long totalRequests = (long) accepted.get() + low.get() + dup.get() + other.get()
                    + http5xx.get() + exc.get();
            double rps = elapsedMs > 0 ? totalRequests * 1000.0 / elapsedMs : 0;
            double acceptedRps = elapsedMs > 0 ? accepted.get() * 1000.0 / elapsedMs : 0;

            System.out.println("SIM mode=simulate"
                    + " viewers=" + viewers
                    + " connected=" + connected
                    + " connectFailed=" + (viewers - connected)
                    + " connectRetries=" + connectRetries(list)
                    + " bidders=" + bidders
                    + " durationMs=" + durationMs
                    + " bidIntervalMs=" + bidIntervalMs
                    + " elapsedMs=" + elapsedMs
                    + " prepareMs=" + prepareMs
                    + " connectP50Ms=" + percentile(connectLats, 0.50)
                    + " connectP99Ms=" + percentile(connectLats, 0.99)
                    + " requests=" + totalRequests
                    + " accepted=" + accepted.get()
                    + " low=" + low.get()
                    + " dup=" + dup.get()
                    + " other=" + other.get()
                    + " http5xx=" + http5xx.get()
                    + " exc=" + exc.get()
                    + " rps=" + formatOne(rps)
                    + " acceptedRps=" + formatOne(acceptedRps)
                    + " bidP50Ms=" + percentile(lats, 0.50)
                    + " bidP95Ms=" + percentile(lats, 0.95)
                    + " bidP99Ms=" + percentile(lats, 0.99)
                    + " bidMaxMs=" + (lats.isEmpty() ? 0 : lats.get(lats.size() - 1))
                    + " expectedBidEvents=" + expected
                    + " receivedBidEvents=" + received
                    + " deliveredPct=" + pct(received, expected)
                    + " minEventsPerConn=" + minPerConn
                    + " zeroEventConns=" + zeroConns
                    + " settleEvents=" + settleEvents
                    + " errorEvents=" + errorEvents);
        }
    }

    // ------------------------------------------------------------ 连接与收发

    private static HttpClient newHttpClient() {
        // 固定 HTTP/1.1：出价接口与 WS 握手都跑在 1.1 上，省掉 JDK 客户端对明文 h2c 的 upgrade 试探。
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    private static List<Viewer> connectAll(HttpClient client, String wsBase, long roomId, int count,
                                           ExecutorService executor) {
        List<Viewer> viewers = new ArrayList<>(count);
        List<Future<?>> futures = new ArrayList<>(count);
        String url = wsBase + "/ws/rooms/" + roomId;
        for (int i = 0; i < count; i++) {
            Viewer v = new Viewer();
            viewers.add(v);
            futures.add(executor.submit(() -> {
                for (int attempt = 1; attempt <= MAX_CONNECT_ATTEMPTS; attempt++) {
                    v.connectAttempts = attempt;
                    try {
                        v.ws = client.newWebSocketBuilder()
                                .connectTimeout(Duration.ofSeconds(10))
                                .buildAsync(URI.create(url), v.listener())
                                .join();
                        return;
                    } catch (Exception e) {
                        if (attempt < MAX_CONNECT_ATTEMPTS) {
                            // 换一条全新连接再试；带一点抖动退避，避免重试又扎堆撞成新一波
                            try {
                                Thread.sleep(40L * attempt + ThreadLocalRandom.current().nextInt(80));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                v.connectError = "interrupted@" + attempt;
                                return;
                            }
                            continue;
                        }
                        // 全部尝试失败不抛：统计里 connected < viewers 自然会显形，不让一条坏连接拖垮整轮；
                        // 异常摘要留给 printConnectErrors 做失败归因
                        v.connectError = shortError(e, (System.nanoTime() - v.connectStartNanos) / 1_000_000L);
                        if (failStackPrinted.getAndIncrement() < 2) {
                            System.out.println("PROGRESS connectStack=" + stackSummary(e));
                        }
                    }
                }
            }));
        }
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (Exception ignored) {
                // 单条提交异常同样留到统计里体现
            }
        }
        return viewers;
    }

    private static int waitConnected(List<Viewer> viewers, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        int ok = 0;
        for (Viewer v : viewers) {
            long remaining = deadline - System.nanoTime();
            boolean done = v.connected.getCount() == 0
                    || (remaining > 0 && v.connected.await(remaining, TimeUnit.NANOSECONDS));
            if (done) {
                ok++;
            }
        }
        return ok;
    }

    /**
     * 建连失败诊断：只有真的有人没连上才打一行（避免正常轮次刷屏），
     * 把失败原因按出现次数排序取前 3 种，空白替换成下划线保持 key=value 可解析，
     * 例如 {@code connectFailed=45 connectErrorSamples=45@HttpConnectTimeoutException:HTTP_connect_timed_out}。
     */
    private static void printConnectErrors(String mode, List<Viewer> viewers, int connected) {
        int failed = viewers.size() - connected;
        if (failed <= 0) {
            return;
        }
        java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (Viewer v : viewers) {
            if (v.connectMs < 0) {
                String err = v.connectError != null ? v.connectError
                        : (v.ws == null ? "no-websocket" : "no-connected-message");
                counts.merge(err, 1, Integer::sum);
            }
        }
        StringBuilder sb = new StringBuilder();
        counts.entrySet().stream()
                .sorted((a, b) -> b.getValue() - a.getValue())
                .limit(3)
                .forEach(e -> sb.append(sb.length() > 0 ? ";" : "")
                        .append(e.getValue()).append('@')
                        .append(e.getKey().replaceAll("\\s+", "_")));
        System.out.println("PROGRESS mode=" + mode + " connectFailed=" + failed
                + " connectErrorSamples=" + sb);
    }

    /** 异常摘要：类名 + 消息 + 根因类 + 失败耗时（截断），用于建连失败归因。 */
    private static String shortError(Throwable t, long elapsedMs) {
        Throwable root = t;
        while ((root instanceof java.util.concurrent.CompletionException
                || root instanceof java.util.concurrent.ExecutionException)
                && root.getCause() != null) {
            root = root.getCause();
        }
        String msg = root.getClass().getSimpleName()
                + (root.getMessage() == null ? "" : ":" + root.getMessage())
                + (root.getCause() == null ? "" : "<-" + root.getCause().getClass().getSimpleName())
                + "@" + elapsedMs + "ms";
        return msg.length() > 160 ? msg.substring(0, 160) : msg;
    }

    /** 失败堆栈摘要：根因 toString + 最上面 4 帧，单行输出便于随 PROGRESS 透出。 */
    private static String stackSummary(Throwable t) {
        Throwable root = t;
        while ((root instanceof java.util.concurrent.CompletionException
                || root instanceof java.util.concurrent.ExecutionException)
                && root.getCause() != null) {
            root = root.getCause();
        }
        StringBuilder sb = new StringBuilder(root.toString());
        StackTraceElement[] st = root.getStackTrace();
        for (int i = 0; i < Math.min(4, st.length); i++) {
            sb.append(" | ").append(st[i]);
        }
        return sb.toString();
    }

    /** 外层建连重试总次数：正常一轮为 0，发生一次失败重连 +1（含重连后仍失败的）。 */
    private static int connectRetries(List<Viewer> viewers) {
        int retries = 0;
        for (Viewer v : viewers) {
            retries += Math.max(0, v.connectAttempts - 1);
        }
        return retries;
    }

    private static List<Long> connectLatencies(List<Viewer> viewers) {
        List<Long> lats = new ArrayList<>(viewers.size());
        for (Viewer v : viewers) {
            if (v.connectMs >= 0) {
                lats.add(v.connectMs);
            }
        }
        Collections.sort(lats);
        return lats;
    }

    private static void closeAll(List<Viewer> viewers, ExecutorService executor) {
        List<Future<?>> futures = new ArrayList<>(viewers.size());
        for (Viewer v : viewers) {
            WebSocket ws = v.ws;
            if (ws == null) {
                continue;
            }
            futures.add(executor.submit(() -> {
                try {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(2, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // 对端已断或超时：进程退出会回收，不必纠缠
                }
            }));
        }
        for (Future<?> f : futures) {
            try {
                f.get(3, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 同上
            }
        }
    }

    /** 一条观众 WS 连接 + 它的收件计数。每个 Viewer 的回调由 JDK WebSocket 串行触发，不需要锁。 */
    private static final class Viewer {
        final AtomicInteger bidEvents = new AtomicInteger();
        final AtomicInteger settleEvents = new AtomicInteger();
        final AtomicInteger errorEvents = new AtomicInteger();
        final CountDownLatch connected = new CountDownLatch(1);
        final long connectStartNanos = System.nanoTime();
        final StringBuilder partial = new StringBuilder();
        volatile long connectMs = -1;
        volatile String connectError;
        /** 本连接实际用了几次建连尝试（含外层重试），用于 connectRetries 统计。 */
        volatile int connectAttempts = 1;
        volatile WebSocket ws;

        WebSocket.Listener listener() {
            return new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                    // WebSocket 消息可能分片到达：拼到 last=true 才算一条完整 JSON
                    partial.append(data);
                    if (last) {
                        String msg = partial.toString();
                        partial.setLength(0);
                        if (msg.contains("\"type\":\"connected\"")) {
                            if (connectMs < 0) {
                                connectMs = (System.nanoTime() - connectStartNanos) / 1_000_000L;
                                connected.countDown();
                            }
                        } else if (msg.contains("\"type\":\"bid\"")) {
                            bidEvents.incrementAndGet();
                        } else if (msg.contains("\"type\":\"settle\"")) {
                            settleEvents.incrementAndGet();
                        }
                    }
                    // 必须继续索要下一帧，否则只会收到第一条消息
                    socket.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    return null;
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error) {
                    errorEvents.incrementAndGet();
                }
            };
        }
    }

    // ---------------------------------------------------------------- HTTP 调用

    /** 注册（忽略结果，可能已存在）+ 登录，成功返回 accessToken，失败返回 null。 */
    private static String prepareAccount(HttpClient client, String httpBase, String username, String password) {
        try {
            String registerBody = "{\"username\":\"" + username + "\",\"nickname\":\"" + username
                    + "\",\"password\":\"" + password + "\"}";
            HttpRequest register = HttpRequest.newBuilder(URI.create(httpBase + "/users"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString(registerBody))
                    .build();
            client.send(register, HttpResponse.BodyHandlers.ofString());

            String loginBody = "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
            HttpRequest login = HttpRequest.newBuilder(URI.create(httpBase + "/users/login"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString(loginBody))
                    .build();
            HttpResponse<String> resp = client.send(login, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return null;
            }
            Matcher m = ACCESS_TOKEN.matcher(resp.body());
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 发一次出价；网络异常返回 null（由调用方计入 exc）。 */
    private static HttpResponse<String> sendBid(HttpClient client, String httpBase, long goodsId,
                                                String token, long priceFen, String requestId) {
        String body = "{\"bidPrice\":" + toYuan(priceFen)
                + ",\"requestId\":\"" + requestId + "\",\"clientTime\":" + System.currentTimeMillis() + "}";
        HttpRequest req = HttpRequest.newBuilder(URI.create(httpBase + "/goods/" + goodsId + "/bid"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            return null;
        }
    }

    private static int parseCode(String body) {
        Matcher m = CODE.matcher(body);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** 分 → 元（两位小数），与接口契约的 DECIMAL(12,2) 对齐。 */
    private static String toYuan(long fen) {
        return String.format(Locale.ROOT, "%d.%02d", fen / 100, Math.abs(fen % 100));
    }

    private static String formatOne(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    private static String pct(long part, long total) {
        if (total <= 0) {
            return "0.00";
        }
        return String.format(Locale.ROOT, "%.2f", part * 100.0 / total);
    }

    /** 分位：sorted 必须已升序；空集合返回 0。 */
    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0L;
        }
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        int clamped = Math.max(0, Math.min(idx, sorted.size() - 1));
        return sorted.get(clamped);
    }
}
