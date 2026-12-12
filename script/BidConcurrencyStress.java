import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 出价并发压测（b5）：用虚拟线程同时发起 N 次出价，验原子性与幂等。
 * <p>
 * 【为什么用 JDK 单文件源码运行，而不是写进工程当测试类】
 * 压测要的是"干净的真实 HTTP 并发"，不经过 Spring 容器、不受测试框架的线程模型影响——
 * 走一遍完整的 Filter→Controller→Service→Redis→MySQL 链路，才验得到真实竞态。
 * 单文件源码（{@code java Xxx.java}）零依赖启动，HttpClient 是 JDK 自带，不必给工程加测试依赖。
 * <p>
 * 【为什么用虚拟线程】
 * 出价是 IO 密集（等 Redis/DB 往返），虚拟线程能以极低栈成本开上千并发，让"同时到达"的窗口足够宽，
 * 竞争才真实——线程池开 200 个平台线程既浪费内存，调度抖动还会把并发窗口打散、削弱竞争。
 * <p>
 * 【为什么用 startGate 让所有线程同一起跑线放行】
 * 若边提交边执行，先提交的线程可能已经跑完全程，后面的还没起跑，根本撞不上。
 * 所有线程先 {@code await()} 在闸门上，任务全部提交后再一次性 {@code countDown()}，
 * 才能把 N 个请求压进同一个瞬间——这是并发压测的标准做法。
 * <p>
 * 【为什么请求体预先备好】
 * 生成 UUID、拼 JSON 的耗时若混进并发窗口，会把各线程的起跑时间拉开，同样削弱竞争。
 * 预生成后线程一放行就只剩"发请求"这一件事。
 * <p>
 * 【为什么只统计结果、不在这里校验】
 * 这里没有 Redis/DB 连接，校验交给外层 PowerShell 用 SQL 与 redis-cli 做——
 * 断言要对着落库与热态的真实状态，不能只信 HTTP 响应（响应说成功不代表热态没被写坏）。
 * <p>
 * 用法：{@code java BidConcurrencyStress.java <baseUrl> <token> <goodsId> <mode> <concurrency> <startPriceFen> <stepFen>}
 * <ul>
 *   <li>{@code distinct}：第 i 个线程出 {@code startPriceFen + i*stepFen}，各自独立 requestId（并发抢价）；</li>
 *   <li>{@code same}：所有线程出同一价、各自独立 requestId（同价并发，验不双写）；</li>
 *   <li>{@code sameRequestId}：所有线程共用一个 requestId（并发幂等，验不重复落库）。</li>
 * </ul>
 * <p>
 * 【token 参数支持逗号分隔的多个令牌（1-4）】
 * 排行榜的核心场景是<b>多个不同用户</b>同时出价，单令牌只能模拟"一个人狂点"。
 * 传多个令牌时第 i 个线程用第 {@code i % 令牌数} 个，模拟多观众交叉出价；
 * 传单个令牌时行为与之前完全一致（b5 的三个场景不受影响）。
 */
public class BidConcurrencyStress {

    /** 从响应体里抠业务码。响应形如 {"code":20000,"msg":"...","data":{...}}，不引 JSON 库只做最小解析。 */
    private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*(\\d+)");

    private static final int CODE_OK = 20000;
    private static final int CODE_PRICE_TOO_LOW = 40907;
    private static final int CODE_DUPLICATE = 40908;

    public static void main(String[] args) throws Exception {
        if (args.length < 7) {
            System.err.println("用法: java BidConcurrencyStress.java <baseUrl> <token> <goodsId> <mode> "
                    + "<concurrency> <startPriceFen> <stepFen>");
            System.exit(2);
        }
        String baseUrl = args[0];
        // 多个令牌用逗号分隔；单令牌时长度为 1，下面的取模退化成"所有线程用同一个"。
        String[] tokens = args[1].split(",");
        long goodsId = Long.parseLong(args[2]);
        String mode = args[3];
        int concurrency = Integer.parseInt(args[4]);
        long startPriceFen = Long.parseLong(args[5]);
        long stepFen = Long.parseLong(args[6]);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        // 预先备好 N 个请求体与幂等号：生成耗时不该混进并发窗口。
        String sharedRequestId = UUID.randomUUID().toString();
        List<String> bodies = new ArrayList<>(concurrency);
        for (int i = 0; i < concurrency; i++) {
            String requestId = "sameRequestId".equals(mode) ? sharedRequestId : UUID.randomUUID().toString();
            long priceFen = "distinct".equals(mode) ? startPriceFen + (i + 1L) * stepFen : startPriceFen;
            bodies.add("{\"bidPrice\":" + toYuan(priceFen) + ",\"requestId\":\"" + requestId
                    + "\",\"clientTime\":" + System.currentTimeMillis() + "}");
        }

        URI uri = URI.create(baseUrl + "/goods/" + goodsId + "/bid");
        CountDownLatch startGate = new CountDownLatch(1);
        List<Long> latencies = Collections.synchronizedList(new ArrayList<>(concurrency));
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger low = new AtomicInteger();
        AtomicInteger dup = new AtomicInteger();
        AtomicInteger other = new AtomicInteger();

        long t0 = System.nanoTime();
        // try-with-resources：ExecutorService 自 Java 19 起实现 AutoCloseable，close 会等待任务结束。
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                final String body = bodies.get(i);
                final String threadToken = tokens[i % tokens.length];
                futures.add(executor.submit(() -> {
                    try {
                        startGate.await();   // 在闸门上等放行
                        long s = System.nanoTime();
                        HttpRequest req = HttpRequest.newBuilder(uri)
                                .header("Authorization", "Bearer " + threadToken)
                                .header("Content-Type", "application/json")
                                .timeout(Duration.ofSeconds(15))
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .build();
                        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                        latencies.add((System.nanoTime() - s) / 1_000_000L);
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
                    } catch (Exception e) {
                        other.incrementAndGet();
                    }
                }));
            }
            startGate.countDown();   // 任务全部提交后一次性放行，把 N 个请求压进同一瞬间
            for (Future<?> f : futures) {
                f.get();
            }
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        Collections.sort(latencies);
        StringBuilder sb = new StringBuilder();
        sb.append("STRESS mode=").append(mode)
                .append(" concurrency=").append(concurrency)
                .append(" total=").append(concurrency)
                .append(" accepted=").append(accepted.get())
                .append(" low=").append(low.get())
                .append(" dup=").append(dup.get())
                .append(" other=").append(other.get())
                .append(" elapsedMs=").append(elapsedMs)
                .append(" p50Ms=").append(percentile(latencies, 0.50))
                .append(" p99Ms=").append(percentile(latencies, 0.99));
        if ("sameRequestId".equals(mode)) {
            sb.append(" requestId=").append(sharedRequestId);
        }
        // 单行 key=value 输出，供外层 PowerShell 解析做断言。
        System.out.println(sb);
    }

    private static int parseCode(String body) {
        Matcher m = CODE.matcher(body);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** 分 → 元（两位小数），与接口契约的 DECIMAL(12,2) 对齐。 */
    private static String toYuan(long fen) {
        return String.format("%d.%02d", fen / 100, Math.abs(fen % 100));
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0L;
        }
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
    }
}
