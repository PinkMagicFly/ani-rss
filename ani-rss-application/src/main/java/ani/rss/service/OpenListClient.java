package ani.rss.service;

import ani.rss.commons.GsonStatic;
import ani.rss.entity.NotificationConfig;
import com.google.gson.*;

import java.io.IOException;
import java.net.*;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;

/** OpenList v4.1.10 / tache v0.2.2. Never infer success from progress or status text. */
public final class OpenListClient {
    public enum State { PENDING, SUCCEEDED, FAILED, CANCELLED, UNKNOWN }
    public record Task(String id, State state, double progress) {}
    public static class Failure extends IOException {
        public final int code;
        Failure(int code) { this.code = code; }
    }

    private final String origin;
    private final String key;
    private final int timeout;

    public OpenListClient(NotificationConfig config, int timeout) {
        origin = origin(config);
        key = config.getOpenListUploadApiKey();
        this.timeout = timeout;
        if (key == null || key.isBlank()) throw new IllegalArgumentException("OpenList 未设置密钥");
    }

    public static String origin(NotificationConfig config) {
        String host = config.getOpenListUploadHost();
        if (host == null || !host.matches("https?://(127\\.0\\.0\\.1|localhost|\\[::1])(:[0-9]{1,5})?/?"))
            throw new IllegalArgumentException("OpenList 仅支持本机回环地址");
        return host.replace("localhost", "127.0.0.1").replaceFirst("/$", "");
    }

    public Task submit(Path source, Path directory) throws IOException {
        JsonObject data = post("fs/copy", Map.of("src_dir", source.getParent().toString(),
                "dst_dir", directory.toString(), "names", List.of(source.getFileName().toString()),
                "overwrite", false, "merge", false, "skip_existing", false));
        JsonArray tasks = data.getAsJsonArray("tasks");
        if (tasks == null || tasks.size() != 1) throw new Failure(0);
        return task(tasks.get(0).getAsJsonObject(), source, directory);
    }

    public Task info(String id, Path source, Path directory, long size) throws IOException {
        JsonObject data = post("task/copy/info?tid=" + URLEncoder.encode(id, UTF_8), Map.of());
        Task task = task(data, source, directory);
        if (!id.equals(task.id())) throw new Failure(0);
        if (task.state() == State.SUCCEEDED && (!Long.toString(size).equals(String.valueOf(data.get("total_bytes")))
                || data.has("error") && !data.get("error").getAsString().isBlank())) throw new Failure(0);
        return task;
    }

    private static String part(Path path) {
        return "[/" + path.getName(0) + "](" + (path.getNameCount() == 1 ? "/" : "/" + path.subpath(1, path.getNameCount())) + ")";
    }

    private static Task task(JsonObject obj, Path source, Path directory) throws Failure {
        if (!obj.getAsJsonPrimitive("id").isString()) throw new Failure(0);
        String id = obj.get("id").getAsString();
        if (!id.matches("[a-zA-Z0-9_.-]{1,128}")) throw new Failure(0);
        if (!obj.has("name") || !("copy " + part(source) + " to " + part(directory)).equals(obj.get("name").getAsString()))
            throw new Failure(0);
        State state = switch (String.valueOf(obj.get("state"))) {
            case "0", "1", "3", "5", "6", "8", "9" -> State.PENDING;
            case "2" -> State.SUCCEEDED;
            case "4" -> State.CANCELLED;
            case "7" -> State.FAILED;
            default -> State.UNKNOWN;
        };
        double progress = obj.has("progress") ? obj.get("progress").getAsDouble() : 0;
        if (!Double.isFinite(progress) || progress < 0 || progress > 100) throw new Failure(0);
        return new Task(id, state, progress);
    }

    private JsonObject post(String route, Map<String, ?> body) throws IOException {
        byte[] json = GsonStatic.toJson(body).getBytes(UTF_8);
        HttpURLConnection connection = (HttpURLConnection) URI.create(origin + "/api/" + route)
                .toURL().openConnection(Proxy.NO_PROXY);
        try {
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(timeout);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Authorization", key);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            // Streaming mode also prevents transparent POST replay on a lost connection.
            connection.setFixedLengthStreamingMode(json.length);
            try (var out = connection.getOutputStream()) { out.write(json); }
            int status = connection.getResponseCode();
            if (status != 200) throw new Failure(status);
            try (var in = connection.getInputStream()) {
                JsonObject reply = JsonParser.parseString(new String(in.readNBytes(65536), UTF_8)).getAsJsonObject();
                int code = Integer.parseInt(reply.get("code").toString());
                if (code != 200) throw new Failure(code);
                return reply.getAsJsonObject("data");
            }
        } finally {
            connection.disconnect();
        }
    }
}
