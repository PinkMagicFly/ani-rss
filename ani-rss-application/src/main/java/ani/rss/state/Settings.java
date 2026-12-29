package ani.rss.state;

import ani.rss.commons.GsonStatic;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.NotificationConfig;
import ani.rss.enums.NotificationTypeEnum;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.bean.copier.CopyOptions;
import cn.hutool.core.date.DateUtil;
import com.google.gson.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static ani.rss.commons.GsonStatic.GSON;

/** Versioned disk representation. The old API list is a projection for existing clients. */
public final class Settings {
    static final int VERSION = 1;
    static final String CONFIG = ConfigUtil.FILE_NAME;
    static final String ANI = AniUtil.FILE_NAME;
    private static final Gson STRICT = GSON.newBuilder().setStrictness(Strictness.STRICT).create();
    private static final List<String> REMOVED = List.of("bgmToken", "bgmAppID", "bgmAppSecret", "bgmRefreshToken", "bgmRedirectUri");

    public record Batch(Config config, List<Ani> subscriptions, Set<String> retired, boolean legacy) {
        Set<String> ids() {
            Set<String> result = new HashSet<>(retired);
            for (Ani ani : subscriptions) {
                if (!result.add(ani.getId())) throw new IllegalArgumentException("订阅 ID 重复或已退役");
            }
            return result;
        }
    }

    static JsonElement read(Path file) throws IOException {
        if (Files.size(file) > 64L * 1024 * 1024) throw new IOException("JSON 文件过大");
        try (var reader = Files.newBufferedReader(file)) {
            JsonElement value = STRICT.fromJson(reader, JsonElement.class);
            if (value == null || value.isJsonNull()) throw new IOException("JSON 文件为空");
            return value;
        } catch (JsonParseException e) {
            throw new IOException(file.getFileName() + " JSON 格式无效");
        }
    }

    private static String batch(JsonObject obj, String name) {
        if (!obj.has("schemaVersion") || !obj.get("schemaVersion").toString().equals(String.valueOf(VERSION))) {
            throw new IllegalArgumentException(name + " schemaVersion 不支持，停止写入");
        }
        String batch = obj.get("batchId").getAsString();
        UUID.fromString(batch);
        return batch;
    }

    public static Batch load(Path dir, Collection<String> report) throws IOException {
        try {
            return decode(dir, report);
        } catch (JsonParseException | NumberFormatException | NullPointerException | IllegalStateException e) {
            throw new IOException("配置字段缺失或类型无效");
        }
    }

    private static Batch decode(Path dir, Collection<String> report) throws IOException {
        JsonObject json = read(dir.resolve(CONFIG)).getAsJsonObject();
        JsonElement ani = read(dir.resolve(ANI));
        boolean legacy = !json.has("schemaVersion");
        String id = legacy ? UUID.randomUUID().toString() : batch(json, CONFIG);
        if (legacy != ani.isJsonArray()) throw new IOException("两个 JSON 版本不一致");
        Set<String> retired = new HashSet<>();
        JsonArray list;
        if (legacy) {
            if (json.has("batchId") || json.has("uploadSettings") || json.has("messageSettings")) {
                throw new IOException("配置缺少 schemaVersion");
            }
            list = ani.getAsJsonArray();
            report.add("旧 JSON 转换到 schemaVersion=1，补全来源 ID 与规则修订号");
        } else {
            JsonObject wrapper = ani.getAsJsonObject();
            if (!id.equals(batch(wrapper, ANI))) throw new IOException("两个 JSON 批次不匹配");
            list = wrapper.getAsJsonArray("subscriptions");
            for (JsonElement old : wrapper.getAsJsonArray("retiredIds")) retired.add(old.getAsString());
            if (json.has("notificationConfigList")) throw new IOException("重复通知配置");
            JsonArray channels = new JsonArray();
            for (String key : List.of("uploadSettings", "messageSettings")) {
                for (JsonElement entry : json.getAsJsonArray(key)) {
                    String type = entry.getAsJsonObject().get("notificationType").getAsString();
                    if (!type.equals(key.equals("uploadSettings") ? "OPEN_LIST_UPLOAD" : "SERVER_CHAN")) {
                        throw new IOException("通知配置类型不匹配");
                    }
                    channels.add(entry);
                }
            }
            json.add("notificationConfigList", channels);
        }
        if (REMOVED.stream().anyMatch(json::has)) report.add("移除 Bangumi 账户字段");
        REMOVED.forEach(json::remove);
        Config config = ConfigUtil.defaults();
        BeanUtil.copyProperties(GSON.fromJson(json, Config.class), config, CopyOptions.create().setIgnoreNullValue(true));
        config.setSchemaVersion(VERSION).setBatchId(id);
        if (config.getLogin().getUsername() == null || config.getLogin().getPassword() == null) {
            throw new IOException("login 配置不完整");
        }
        if (!json.has("downloadToolType") || json.get("downloadToolType").isJsonNull()
                || !"qBittorrent".equals(config.getDownloadToolType())) {
            report.add("downloadToolType 需配置 qBittorrent，暂停自动投递");
            if (!json.has("downloadToolType") || json.get("downloadToolType").isJsonNull()) config.setDownloadToolType("");
        }
        if (!json.has("upload")) report.add("缺少全局 upload");
        channels(config, report);
        ConfigUtil.format(config);
        List<Ani> subscriptions = parseSubscriptions(list, config, legacy, report);
        Batch result = new Batch(config, subscriptions, retired, legacy);
        result.ids();
        return result;
    }

    public static List<Ani> parseSubscriptions(JsonArray list, Config config, boolean legacy, Collection<String> report) {
        List<Ani> result = new ArrayList<>();
        for (JsonElement element : list) {
            Ani ani = GSON.fromJson(element, Ani.class);
            if (!legacy && (ani.getId() == null || ani.getSourceId() == null || ani.getRuleRevision() == null
                    || ani.getTorrentBans() == null || ani.getNotDownload() == null || ani.getUpload() == null
                    || ani.getMessage() == null || ani.getStandbyRssList() == null
                    || ani.getStandbyRssList().stream().anyMatch(rss -> rss.getSourceId() == null))) {
                throw new IllegalArgumentException("订阅身份、开关或规则不完整");
            }
            if (ani.getUpload() == null) report.add("订阅缺少 upload，沿用全局设置");
            if (ani.getMessage() == null) report.add("订阅缺少 message，沿用旧默认值");
            if (ani.getReleaseDate() == null && ani.getYear() != null && ani.getMonth() != null && ani.getDate() != null) {
                try {
                    ani.setReleaseDate(DateUtil.parse(ani.getYear() + "-" + ani.getMonth() + "-" + ani.getDate(), "yyyy-M-d"));
                } catch (RuntimeException ignored) {
                    report.add("旧日期无效，沿用默认 releaseDate");
                }
            }
            SubscriptionRules.initialize(ani);
            BeanUtil.copyProperties(AniUtil.createAni(config), ani, CopyOptions.create().setIgnoreNullValue(true).setOverride(false));
            ani.setFormBatch(config.getBatchId());
            AniUtil.verify(ani);
            result.add(ani);
        }
        return result;
    }

    public static void channels(Config config, Collection<String> report) {
        List<NotificationConfig> keep = new ArrayList<>();
        Set<NotificationTypeEnum> enabled = new HashSet<>();
        for (NotificationConfig n : config.getNotificationConfigList()) {
            var type = n.getNotificationType();
            if (type != NotificationTypeEnum.OPEN_LIST_UPLOAD && type != NotificationTypeEnum.SERVER_CHAN) {
                report.add("移除废弃 notificationConfigList 渠道");
                continue;
            }
            if (n.getEnable() == null) {
                n.setEnable(false);
                report.add("通知缺少 enable，保持停用");
            }
            if (n.getEnable() && !enabled.add(type)) throw new IllegalArgumentException(type + " 有多条启用配置，请先解决冲突");
            if (type == NotificationTypeEnum.OPEN_LIST_UPLOAD && (n.getOpenListUploadHost() == null
                    || n.getOpenListUploadPath() == null || n.getOpenListUploadApiKey() == null)) {
                report.add("OpenList 缺少连接或目标字段，请核对");
            }
            if (type == NotificationTypeEnum.SERVER_CHAN && n.getServerChanSendKey() == null) {
                report.add("Server酱缺少 serverChanSendKey，请核对");
            }
            if (n.getStatusList() == null || n.getStatusList().stream().anyMatch(Objects::isNull)) {
                report.add("通知 statusList 缺失或包含未知事件");
                if (n.getStatusList() != null) n.setStatusList(n.getStatusList().stream().filter(Objects::nonNull).toList());
            }
            keep.add(n);
        }
        if (!enabled.contains(NotificationTypeEnum.OPEN_LIST_UPLOAD)) report.add("无启用的 OpenList 上传配置");
        if (!enabled.contains(NotificationTypeEnum.SERVER_CHAN)) report.add("无启用的 Server酱配置");
        config.setNotificationConfigList(keep);
    }

    static String configJson(Config config) {
        JsonObject json = GSON.toJsonTree(config).getAsJsonObject();
        REMOVED.forEach(json::remove);
        json.remove("notificationConfigList");
        JsonArray upload = new JsonArray(), messages = new JsonArray();
        for (NotificationConfig n : config.getNotificationConfigList()) {
            boolean isUpload = n.getNotificationType() == NotificationTypeEnum.OPEN_LIST_UPLOAD;
            if (!isUpload && n.getNotificationType() != NotificationTypeEnum.SERVER_CHAN) continue;
            JsonObject entry = GSON.toJsonTree(n).getAsJsonObject();
            entry.keySet().removeIf(k -> !k.startsWith(isUpload ? "openListUpload" : "serverChan")
                    && !Set.of("notificationType","enable","retry","comment","sort","statusList","notificationTemplate").contains(k));
            (isUpload ? upload : messages).add(entry);
        }
        json.add("uploadSettings", upload);
        json.add("messageSettings", messages);
        return GsonStatic.toJson(json);
    }

    static String aniJson(String batch, List<Ani> subscriptions, Set<String> retired) {
        JsonArray list = GSON.toJsonTree(subscriptions).getAsJsonArray();
        list.forEach(entry -> entry.getAsJsonObject().remove("formBatch"));
        return GsonStatic.toJson(Map.of("schemaVersion", VERSION, "batchId", batch,
                "subscriptions", list, "retiredIds", retired));
    }

    static JsonObject checkBatch(Path path, String expected) throws IOException {
        JsonObject json = read(path).getAsJsonObject();
        if (!batch(json, path.getFileName().toString()).equals(expected)) throw new IOException("配置已切换，请刷新");
        return json;
    }
}
