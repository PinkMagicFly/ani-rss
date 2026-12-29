package ani.rss.baseline;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static java.nio.charset.StandardCharsets.UTF_8;

/** One loopback origin per test. Unknown routes never fall through to real services. */
final class LocalServices extends ProxySelector implements AutoCloseable {
    static final Path FIXTURES = Path.of("src/test/resources/v18");
    static final String ORIGIN = "http://fixture.invalid";
    static final String ADD = "POST /api/v2/torrents/add";
    static final String INFO = "GET /api/v2/torrents/info";
    static final String PUSH = "POST /send/sample.send";
    static final String COPY = "POST /api/fs/copy";
    static final String LIST = "POST /api/fs/list";

    private final ProxySelector previous = ProxySelector.getDefault();
    private final HttpServer server;
    private final Map<String, Integer> requests = new ConcurrentHashMap<>();
    final String base;
    private final java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newCachedThreadPool();
    volatile String torrents = "[]";
    volatile Runnable onLookup = () -> {};
    volatile String addResponse = "Ok.";
    volatile Runnable onAdd = () -> {};

    LocalServices() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", this::handle);
        server.setExecutor(workers);
        server.start();
        ProxySelector.setDefault(this);
    }

    @Override
    public List<Proxy> select(URI uri) {
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost())
                || uri.getPort() != server.getAddress().getPort()) {
            throw new AssertionError("Only the test server is allowed");
        }
        return List.of(Proxy.NO_PROXY);
    }

    @Override
    public void connectFailed(URI uri, SocketAddress address, IOException cause) {
        throw new AssertionError(cause);
    }

    Map<String, Integer> calls() {
        return Map.copyOf(requests);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            String route = exchange.getRequestMethod() + " " + path;
            requests.merge(route, 1, Integer::sum);
            byte[] body;
            if (route.matches("GET /rss/(main|mirror|alternate|ova|late)")) {
                String xml = Files.readString(FIXTURES.resolve(path.substring(5) + ".xml"));
                body = xml.replace(ORIGIN, base).getBytes(UTF_8);
            } else if (route.matches("GET /(main|mirror|alternate|ova|late)/[a-f0-9]{40}\\.torrent")) {
                Path dir = path.startsWith("/late/") ? FIXTURES.resolve("torrents/L/Late/Season 1") : FIXTURES;
                body = Files.readAllBytes(dir.resolve(Path.of(path).getFileName()));
            } else {
                String response = switch (route) {
                    case "POST /api/v2/auth/login" -> "Ok.";
                    case "GET /rss/empty" -> "<rss><channel/></rss>";
                    case "GET /rss/slow" -> {
                        try { Thread.sleep(1800); } catch (InterruptedException ignored) {}
                        yield "<rss><channel/></rss>";
                    }
                    case INFO -> {
                        if (exchange.getRequestURI().getQuery() != null) onLookup.run();
                        yield torrents;
                    }
                    case ADD -> {
                        onAdd.run();
                        yield addResponse;
                    }
                    case PUSH -> """
                            {"code":0,"message":"success","data":{}}
                            """;
                    case COPY -> """
                            {"code":200,"data":{"tasks":[{"id":"copy-1"}]}}
                            """;
                    case LIST -> """
                            {"code":200,"data":{"content":[{"name":"sample.mkv","size":7,"is_dir":false}]}}
                            """;
                    default -> null;
                };
                if (response == null) {
                    exchange.sendResponseHeaders(path.equals("/rss/bad") ? 502 : 404, -1);
                    return;
                }
                body = response.getBytes(UTF_8);
            }
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
        ProxySelector.setDefault(previous);
    }
}
