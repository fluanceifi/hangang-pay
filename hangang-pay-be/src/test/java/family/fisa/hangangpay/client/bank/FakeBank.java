package family.fisa.hangangpay.client.bank;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.http.HttpStatus;

/** 정해 둔 응답을 차례로 보내는 시험용 은행 서버. 마지막 응답은 계속 되풀이한다. */
public class FakeBank implements AutoCloseable {

    /** 은행이 보낼 수 있는 응답 하나 */
    public record Reply(String name, Sender sender) {

        @Override
        public String toString() {
            return name;
        }
    }

    @FunctionalInterface
    public interface Sender {
        void send(HttpExchange exchange) throws IOException, InterruptedException;
    }

    private static final String SUCCESS_BODY =
            """
            {"isSuccess":true,"status":"OK","code":"OK","message":"ok","result":{"transactionUuid":"-",\
            "bankTransactionId":101,"status":"SUCCESS","confirmedAt":"2026-05-25T10:00:00",\
            "fromBalance":0,"toBalance":10000}}""";

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final CountDownLatch closed = new CountDownLatch(1);
    private final List<String> received = new CopyOnWriteArrayList<>();
    private volatile List<Reply> replies = List.of();

    public FakeBank() {
        try {
            server =
                    HttpServer.create(
                            new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    /** 성공. 결제, 취소, 상태 조회에 모두 쓴다. */
    public static Reply success() {
        return new Reply("200 성공", exchange -> write(exchange, 200, SUCCESS_BODY));
    }

    /** 은행 애플리케이션이 오류 코드를 담아 보내는 응답 */
    public static Reply error(int status, String code) {
        String body =
                """
                {"isSuccess":false,"status":"%s","code":"%s","message":"은행 오류"}"""
                        .formatted(HttpStatus.valueOf(status).name(), code);
        return new Reply(status + " " + code, exchange -> write(exchange, status, body));
    }

    /** 은행 앞의 프록시가 보내는, 은행 오류 코드가 없는 응답 */
    public static Reply proxyError(int status) {
        return new Reply(
                status + " 은행 코드 없음",
                exchange -> write(exchange, status, "<html>" + status + "</html>"));
    }

    /** 응답 없이 연결을 끊는다. */
    public static Reply dropped() {
        return new Reply("응답 전에 연결 끊김", HttpExchange::close);
    }

    /** 200을 보내다가 본문 중간에서 연결을 끊는다. */
    public static Reply cutOff() {
        return new Reply(
                "200 본문 중간에 연결 끊김",
                exchange -> {
                    byte[] body = SUCCESS_BODY.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body, 0, body.length / 2);
                    exchange.getResponseBody().flush();
                    exchange.close();
                });
    }

    /** 요청을 받고 아무 답도 하지 않는다. */
    public Reply silent() {
        return new Reply("응답 없음", exchange -> closed.await());
    }

    public String url() {
        return "http://%s:%d"
                .formatted(
                        server.getAddress().getAddress().getHostAddress(),
                        server.getAddress().getPort());
    }

    public void willReply(Reply... replies) {
        received.clear();
        this.replies = List.of(replies);
    }

    /** 받은 요청. "주소 본문" 형태 */
    public List<String> received() {
        return received;
    }

    @Override
    public void close() {
        closed.countDown();
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Reply reply;
        synchronized (received) {
            reply = replies.get(Math.min(received.size(), replies.size() - 1));
            received.add(exchange.getRequestURI() + " " + body);
        }
        try (exchange) {
            reply.sender().send(exchange);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void write(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders()
                .set("Content-Type", body.startsWith("{") ? "application/json" : "text/html");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
