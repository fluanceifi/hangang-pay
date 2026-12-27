package family.fisa.hangangpaybank.domain.blockchain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.web3j.crypto.TransactionDecoder;
import org.web3j.utils.Numeric;

/** 서명 계정 하나의 nonce 규칙을 지키는 시험용 블록체인 노드. 이미 쓴 nonce로 보낸 트랜잭션은 거절하고, 받은 트랜잭션은 바로 확정한다. */
public class FakeBlockchainNode implements AutoCloseable {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final HttpServer server;
    private final List<String> accepted = new ArrayList<>();
    private final Set<Integer> clientPorts = ConcurrentHashMap.newKeySet();

    public FakeBlockchainNode() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/", this::handle);
        server.start();
    }

    public String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public synchronized int acceptedCount() {
        return accepted.size();
    }

    public int connectionCount() {
        return clientPorts.size();
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        clientPorts.add(exchange.getRemoteAddress().getPort());
        JsonNode request = objectMapper.readTree(exchange.getRequestBody());
        byte[] body = answer(request).getBytes();
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private String answer(JsonNode request) {
        String param = request.path("params").path(0).asText();
        return switch (request.path("method").asText()) {
            case "eth_getTransactionCount" -> nextNonce();
            case "eth_sendRawTransaction" -> accept(param);
            case "eth_getTransactionReceipt" ->
                    result(
                            """
                            {"transactionHash":"%s","blockNumber":"0x1","status":"0x1"}"""
                                    .formatted(param));
            default -> result("\"0x%064x\"".formatted(1));
        };
    }

    /** 실제 노드처럼 답이 도착하는 데 시간이 걸린다. 그 사이 다른 요청도 같은 번호를 받을 수 있다. */
    private String nextNonce() {
        int nonce = acceptedCount();
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return result("\"0x%x\"".formatted(nonce));
    }

    private synchronized String accept(String signedTransaction) {
        int nonce = TransactionDecoder.decode(signedTransaction).getNonce().intValueExact();
        if (nonce != accepted.size()) {
            return """
                    {"jsonrpc":"2.0","id":0,"error":{"code":-32001,"message":"Nonce too low"}}""";
        }
        String txHash =
                Numeric.toHexString(
                        org.web3j.crypto.Hash.sha3(
                                Numeric.hexStringToByteArray(signedTransaction)));
        accepted.add(txHash);
        return result("\"" + txHash + "\"");
    }

    private static String result(String value) {
        return "{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":" + value + "}";
    }
}
