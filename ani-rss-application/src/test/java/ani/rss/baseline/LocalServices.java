package ani.rss.baseline;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

import static java.nio.charset.StandardCharsets.UTF_8;

/** One loopback origin per test. Unknown routes never fall through to real services. */
final class LocalServices extends ProxySelector implements AutoCloseable {
    static final Path FIXTURES = Path.of("src/test/resources/v18");
    static final String ORIGIN = "http://fixture.invalid";
    static final String ADD = "POST /api/v2/torrents/add";
    static final String INFO = "GET /api/v2/torrents/info";
    static final String PUSH = "POST /send/sample.send";
    static final String COPY = "POST /api/fs/copy";
    static final String QUERY = "POST /api/task/copy/info";
    static final String FILES = "GET /api/v2/torrents/files";
    static final String LIST = "POST /api/fs/list";

    private final ProxySelector previous = ProxySelector.getDefault();
    private final HttpServer server;
    private final Map<String, Integer> requests = new ConcurrentHashMap<>();
    record Call(String route, String query, long at, String body) {}
    final List<Call> timeline = new CopyOnWriteArrayList<>();
    LongSupplier now = System::currentTimeMillis;
    private final Map<String, ConcurrentLinkedQueue<String>> scripts = new ConcurrentHashMap<>();

    void script(String route, String... replies) {
        scripts.put(route, new ConcurrentLinkedQueue<>(List.of(replies)));
    }

    final String base;
    private final java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newCachedThreadPool();
    volatile String torrents = "[]";
    volatile Runnable onLookup = () -> {};
    volatile Runnable onInventory = () -> {};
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
            String request = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
            String path = exchange.getRequestURI().getPath();
            String route = exchange.getRequestMethod() + " " + path;
            requests.merge(route, 1, Integer::sum);
            String query = exchange.getRequestURI().getQuery();
            timeline.add(new Call(route, query, now.getAsLong(), request));
            var queue = scripts.get(route.equals(QUERY) ? route + "?" + query : route);
            if (queue != null) {
                String reply = queue.poll();
                if (reply == null || "DROP".equals(reply)) return;
                if ("TIMEOUT".equals(reply) || "METADATA_TIMEOUT".equals(reply)) {
                    try { Thread.sleep("METADATA_TIMEOUT".equals(reply) ? 6500 : 2000); } catch (InterruptedException ignored) {}
                    return;
                }
                if (reply.startsWith("HTTP ")) {
                    exchange.sendResponseHeaders(Integer.parseInt(reply.substring(5)), -1);
                    return;
                }
                if (route.equals("GET /trackers")) exchange.getResponseHeaders().set("Content-Type", "text/plain");
                if (exchange.getRequestHeaders().containsKey("Authorization") && path.startsWith("/v0/"))
                    requests.merge("unexpected Authorization", 1, Integer::sum);
                byte[] bytes = "COVER_PNG".equals(reply) ? Files.readAllBytes(Path.of("src/main/resources/image/cover.png"))
                        : reply.getBytes(UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                return;
            }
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
                        onInventory.run();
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
