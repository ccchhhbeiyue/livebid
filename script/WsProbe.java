import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 阶段1-5 的 WebSocket 冒烟客户端（JDK 单文件运行）。
 * <p>
 * 【为什么不用 .NET 的 ClientWebSocket】
 * Windows 上它走 WinHTTP，后者会把 Upgrade 与自己加的 keep-alive 合并成
 * {@code Connection: upgrade, keep-alive}，然后自己拒绝这个请求。
 * 服务端是对的（curl 能拿到 101 与第一帧），所以换 JDK 内置的 java.net.http.WebSocket。
 * <p>
 * 【为什么报告写文件而不是直接打 stdout】
 * PowerShell 捕获子进程 stdout 时按控制台代码页解码，中文会毁掉。
 * 写 UTF-8 文件再由父脚本读取，两边都确定。
 * <p>
 * 用法：java WsProbe.java &lt;wsBase&gt; &lt;roomId&gt; &lt;reportFile&gt; [channel|event] [等待毫秒]
 */
public class WsProbe {

    private static int pass = 0;
    private static int fail = 0;
    private static final StringBuilder report = new StringBuilder();

    public static void main(String[] args) throws Exception {
        String wsBase = args[0];
        long roomId = Long.parseLong(args[1]);
        Path reportFile = Path.of(args[2]);
        String mode = args.length > 3 ? args[3] : "channel";

        if ("event".equals(mode)) {
            runEventMode(wsBase, roomId, args.length > 4 ? Long.parseLong(args[4]) : 5000L);
        } else {
            runChannelMode(wsBase, roomId);
        }

        report.append('\n').append("汇总  通过=").append(pass).append("  失败=").append(fail).append('\n');
        Files.writeString(reportFile, report.toString(), StandardCharsets.UTF_8);
        System.exit(fail > 0 ? 1 : 0);
    }

    /** 通道与心跳用例（w1）。 */
    private static void runChannelMode(String wsBase, long roomId) throws Exception {
        String roomUrl = wsBase + "/ws/rooms/" + roomId;

        // ---- 1 连接即订阅：先收到 connected ---------------------------------
        Probe p1 = connect(roomUrl);
        String connected = p1.take(3000);
        check("连接后收到 connected", connected != null && connected.contains("\"type\":\"connected\""), "回包=" + connected);
        check("connected 带回 roomId", connected != null && connected.contains("\"roomId\":" + roomId), "roomId=" + roomId);
        check("首条连接 onlineCount=1", connected != null && connected.contains("\"onlineCount\":1"), "回包=" + connected);

        // ---- 2 心跳：ping → pong --------------------------------------------
        p1.send("{\"type\":\"ping\"}");
        String pong = p1.take(3000);
        check("ping 得到 pong", pong != null && pong.contains("\"type\":\"pong\""), "回包=" + pong);
        check("pong 带时间戳", pong != null && pong.contains("\"ts\":"), "回包=" + pong);

        // ---- 3 在线计数：第二条连接看到 2 -----------------------------------
        Probe p2 = connect(roomUrl);
        String c2 = p2.take(3000);
        check("第二条连接 onlineCount=2", c2 != null && c2.contains("\"onlineCount\":2"), "回包=" + c2);

        p2.close();
        Thread.sleep(800);   // 等服务端的关闭回调跑完

        Probe p3 = connect(roomUrl);
        String c3 = p3.take(3000);
        check("断开一条后新连接看到 onlineCount=2（1 旧 + 1 新）", c3 != null && c3.contains("\"onlineCount\":2"), "回包=" + c3);

        // ---- 4 入站只认 ping：业务指令与垃圾消息都不该影响连接 -------------
        p1.send("{\"type\":\"bid\",\"price\":99999}");
        check("业务指令被忽略（无回包）", p1.take(1200) == null, "预期无回包");

        p1.send("这不是 JSON");
        check("非法 JSON 被忽略（无回包）", p1.take(1200) == null, "预期无回包");

        p1.send("{\"type\":\"ping\"}");
        String pong2 = p1.take(3000);
        check("连接仍然存活（还能收到 pong）", pong2 != null && pong2.contains("\"type\":\"pong\""), "回包=" + pong2);

        p1.close();
        p3.close();

        // ---- 5 握手闸门 -----------------------------------------------------
        check("房间不存在时拒握手", handshakeFails(wsBase + "/ws/rooms/99999999"), "roomId=99999999");
        check("roomId 不是数字时拒握手", handshakeFails(wsBase + "/ws/rooms/abc"), "roomId=abc");
        check("缺 roomId 时拒握手", handshakeFails(wsBase + "/ws/rooms/"), "路径=/ws/rooms/");
        check("多一层路径时拒握手", handshakeFails(roomUrl + "/extra"), "路径多一段");
    }

    /**
     * 事件模式：连上房间后把收到的每条消息原样写进报告，由父脚本做断言（w2/w3）。
     * <p>
     * 为什么不在这里断言：事件内容随业务演进（w2 只验证扇出、w3 才有出价事件），
     * 把断言留在脚本里才能让同一个探测程序服务两个阶段的验证。
     */
    private static void runEventMode(String wsBase, long roomId, long waitMillis) throws Exception {
        Probe probe = connect(wsBase + "/ws/rooms/" + roomId);
        report.append("收到  ").append(probe.take(3000)).append('\n');
        long deadline = System.currentTimeMillis() + waitMillis;
        while (System.currentTimeMillis() < deadline) {
            String msg = probe.take(500);
            if (msg != null) {
                report.append("收到  ").append(msg).append('\n');
            }
        }
        probe.close();
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            report.append("通过  ").append(name).append("  ").append(detail).append('\n');
        } else {
            fail++;
            report.append("失败  ").append(name).append("  ").append(detail).append('\n');
        }
    }

    private static Probe connect(String url) {
        Probe probe = new Probe();
        WebSocket ws = HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .buildAsync(URI.create(url), probe.listener)
                .join();
        probe.ws = ws;
        return probe;
    }

    private static boolean handshakeFails(String url) {
        try {
            connect(url).close();
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    /** 一条连接 + 一个收件箱。 */
    private static final class Probe {
        private final BlockingQueue<String> inbox = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();
        private WebSocket ws;

        private final WebSocket.Listener listener = new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                partial.append(data);
                if (last) {
                    inbox.offer(partial.toString());
                    partial.setLength(0);
                }
                // 必须再要一帧，否则只收得到第一条
                webSocket.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                inbox.offer("__CLOSE__");
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                inbox.offer("__ERROR__:" + error.getMessage());
            }
        };

        private void send(String text) {
            ws.sendText(text, true).join();
        }

        /** 取一条消息；超时返回 null。关闭帧与错误帧也算"没收到业务消息"。 */
        private String take(long timeoutMillis) throws InterruptedException {
            String msg = inbox.poll(timeoutMillis, TimeUnit.MILLISECONDS);
            if (msg == null || msg.startsWith("__")) {
                return null;
            }
            return msg;
        }

        private void close() {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join();
            } catch (Exception ignored) {
                // 已经断开就算了
            }
        }
    }
}
