package ani.rss.util.other;

import ani.rss.entity.*;
import ani.rss.state.LocalFiles;
import ani.rss.state.Settings;
import ani.rss.util.basic.HttpReq;
import cn.hutool.core.date.DateTime;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.resource.ResourceUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.SecureUtil;
import cn.hutool.http.HttpUtil;
import lombok.extern.slf4j.Slf4j;
import wushuo.tmdb.api.entity.Tmdb;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

@Slf4j
public class AniUtil {

    public static final List<Ani> ANI_LIST = new CopyOnWriteArrayList<>();
    public static final String FILE_NAME = "ani.v2.json";
    private static final List<String> OFFSET_SCOPE_LIST = List.of(
            Ani.OFFSET_SCOPE_RENAME,
            Ani.OFFSET_SCOPE_EPISODE,
            Ani.OFFSET_SCOPE_BOTH
    );

    /**
     * 获取订阅配置文件
     *
     * @return
     */
    public static File getAniFile() {
        File configDir = ConfigUtil.getConfigDir();
        return new File(configDir + File.separator + FILE_NAME);
    }

    /**
     * 加载订阅
     */
    public static void load() {
        try {
            LocalFiles.live().startup();
            Settings.Batch batch = Settings.load(ConfigUtil.getConfigDir().toPath(), new LinkedHashSet<>());
            ConfigUtil.CONFIG.setBatchId(batch.config().getBatchId()).setSchemaVersion(batch.config().getSchemaVersion());
            ANI_LIST.clear();
            ANI_LIST.addAll(batch.subscriptions());
        } catch (Exception e) {
            throw new IllegalStateException("加载订阅失败", e);
        }
    }

    public static synchronized void sync() {
        LocalFiles.live().saveSubscriptions(ConfigUtil.CONFIG.getBatchId(), ANI_LIST);
    }

    public static synchronized void replaceSubscriptions(List<Ani> next) {
        LocalFiles.live().saveSubscriptions(ConfigUtil.CONFIG.getBatchId(), next);
        ANI_LIST.clear();
        ANI_LIST.addAll(next);
    }

    public static Ani getAni(String url, String type, String bgmUrl, String tmdbUrl, String title, List<String> notes) {
        Config config = ConfigUtil.CONFIG;
        type = StrUtil.blankToDefault(type, "mikan");
        String subject = SubscriptionMetadata.bangumi(bgmUrl);
        var link = SubscriptionMetadata.tmdb(tmdbUrl);
        Ani ani = createAni().setUrl(url.trim()).setType(type).setSubgroup("未知字幕组");
        if ("mikan".equals(type)) {
            try {
                MikanUtil.getMikanInfo(ani, MikanUtil.getSubgroupId(url));
            } catch (RuntimeException e) {
                if (subject.isEmpty() && link == null && StrUtil.isBlank(title))
                    throw new SubscriptionMetadata.InputError("蜜柑资料暂不可用，请提供条目链接或名称");
                notes.add("蜜柑资料暂不可用，请核对字幕组");
            }
        }
        if (!subject.isEmpty()) {
            if (StrUtil.isNotBlank(ani.getBgmUrl()) && !subject.equals(SubscriptionMetadata.bangumi(ani.getBgmUrl())))
                notes.add("已采用手填 Bangumi 链接，请核对蜜柑关联");
            ani.setBgmUrl(subject);
        }
        SubscriptionMetadata.fill(ani, title, link, notes);

        // 只下载最新集
        Boolean downloadNew = config.getDownloadNew();
        // 默认启用全局排除
        Boolean enabledExclude = config.getEnabledExclude();
        // 默认导入全局排除
        Boolean importExclude = config.getImportExclude();
        // 全局排除
        List<String> exclude = config.getExclude();

        // 默认导入全局排除
        if (importExclude) {
            exclude = new ArrayList<>(exclude);
            exclude.addAll(ani.getExclude());
            exclude = exclude.stream().distinct().toList();
            ani.setExclude(exclude);
        }

        ani
                // 只下载最新集
                .setDownloadNew(downloadNew)
                // 是否启用全局排除
                .setGlobalExclude(enabledExclude)
                .setOffsetScope(StrUtil.blankToDefault(ani.getOffsetScope(), Ani.OFFSET_SCOPE_BOTH))
                // type mikan or other
                .setType(type);


        List<StandbyRss> standbyRssList = ani.getStandbyRssList();

        boolean copyMasterToStandby = config.getCopyMasterToStandby();
        boolean standbyRss = config.getStandbyRss();
        if (copyMasterToStandby && standbyRss) {
            StandbyRss copyStandbyRss = new StandbyRss()
                    .setUrl(url.trim())
                    .setOffset(0)
                    .setLabel(ani.getSubgroup());
            standbyRssList.add(copyStandbyRss);
        }

        if (ani.getOva()) {
            return ani;
        }

        // 自动推断剧集偏移
        if (config.getOffset()) {
            String s = HttpReq.get(url)
                    .timeout(config.getRssTimeout() * 1000)
                    .thenFunction(res -> {
                        HttpReq.assertStatus(res);
                        return res.body();
                    });
            List<Item> items = ItemsUtil.getItems(ani, s, new Item());
            if (items.isEmpty()) {
                return ani;
            }
            Double offset = -(items.stream()
                    .map(Item::getEpisode)
                    .min(Comparator.comparingDouble(i -> i))
                    .get() - 1);
            log.debug("自动获取到剧集偏移为 {}", offset);
            ani.setOffset(offset.intValue());

            for (StandbyRss rss : standbyRssList) {
                rss.setOffset(offset.intValue());
            }
        }
        return ani;
    }


    public static String saveJpg(String coverUrl) {
        return saveJpg(coverUrl, false);
    }

    /**
     * 保存图片
     *
     * @param coverUrl
     * @param isOverride 是否覆盖
     * @return
     */
    public static String saveJpg(String coverUrl, Boolean isOverride) {
        File dir = new File(ConfigUtil.getConfigDir(), "files");
        String fallback = "cover.png";
        synchronized (LocalFiles.class) {
            File defaultImage = new File(dir, fallback);
            if (!defaultImage.isFile()) FileUtil.writeBytes(ResourceUtil.readBytes("image/cover.png"), defaultImage);
        }
        if (StrUtil.isBlank(coverUrl)) return fallback;
        String hash = SecureUtil.md5(coverUrl);
        String suffix;
        try {
            var uri = java.net.URI.create(coverUrl);
            if (uri.getHost() == null || !("https".equalsIgnoreCase(uri.getScheme())
                    || "http".equalsIgnoreCase(uri.getScheme()))) return fallback;
            suffix = FileUtil.extName(uri.getPath());
        } catch (IllegalArgumentException e) {
            return fallback;
        }
        if (!suffix.matches("(?i)jpe?g|png|webp|gif")) suffix = "jpg";
        String filename = hash.charAt(0) + "/" + hash + "." + suffix;
        File file = new File(dir, filename);
        if (file.isFile() && !isOverride) return filename;
        // Only hold the snapshot lock during the atomic local update, never during a CDN timeout.
        try {
            byte[] bytes;
            try (var res = HttpReq.get(coverUrl).timeout(5000).executeAsync()) {
                HttpReq.assertStatus(res);
                bytes = res.bodyStream().readNBytes(8 * 1024 * 1024 + 1);
            }
            if (bytes.length > 8 * 1024 * 1024 || !isImage(bytes))
                throw new java.io.IOException("封面无效");
            synchronized (LocalFiles.class) {
                if (file.isFile() && !isOverride) return filename;
                Files.createDirectories(file.toPath().getParent());
                var temp = Files.createTempFile(file.toPath().getParent(), ".cover-", ".tmp");
                try {
                    Files.write(temp, bytes);
                    Files.move(temp, file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temp);
                }
            }
            return filename;
        } catch (Exception e) {
            log.warn("封面更新失败，保留已有图片 {}", e.getClass().getSimpleName());
            return file.isFile() ? filename : fallback;
        }
    }

    private static boolean isImage(byte[] bytes) {
        if (bytes.length < 12) return false;
        String signature = new String(bytes, 0, 12, StandardCharsets.ISO_8859_1);
        return signature.startsWith("\377\330\377") || signature.startsWith("\211PNG\r\n\032\n")
                || signature.startsWith("GIF87a") || signature.startsWith("GIF89a")
                || (signature.startsWith("RIFF") && signature.endsWith("WEBP"));
    }

    /**
     * 校验参数
     *
     * @param ani
     */
    public static void verify(Ani ani) {
        String url = ani.getUrl();
        List<String> exclude = ani.getExclude();
        Integer season = ani.getSeason();
        Integer offset = ani.getOffset();
        String offsetScope = ani.getOffsetScope();
        String title = ani.getTitle();
        Assert.notBlank(url, "RSS URL 不能为空");
        if (Objects.isNull(exclude)) {
            ani.setExclude(new ArrayList<>());
        }
        Assert.notNull(season, "季不能为空");
        Assert.notBlank(title, "标题不能为空");
        Assert.notNull(offset, "集数偏移不能为空");
        if (StrUtil.isBlank(offsetScope)) {
            ani.setOffsetScope(Ani.OFFSET_SCOPE_BOTH);
        }
        Assert.isTrue(OFFSET_SCOPE_LIST.contains(ani.getOffsetScope()), "集数偏移作用范围错误");

        Boolean customRssScheduleEnable = ani.getCustomRssScheduleEnable();
        List<Integer> rssScheduleWeeks = ani.getRssScheduleWeeks();
        String rssScheduleTime = ani.getRssScheduleTime();
        if (Boolean.TRUE.equals(customRssScheduleEnable)) {
            Assert.notEmpty(rssScheduleWeeks, "自定义RSS计划星期不能为空");
            rssScheduleWeeks.forEach(week -> Assert.isTrue(week >= 1 && week <= 7, "自定义RSS计划星期范围必须在1到7"));
            Assert.notBlank(rssScheduleTime, "自定义RSS计划时间不能为空");
            Assert.isTrue(ReUtil.isMatch("^([01]\\d|2[0-3]):[0-5]\\d$", rssScheduleTime), "自定义RSS计划时间格式必须为HH:mm");
        }

        Boolean autoDeleteLocalFilesEnable = ani.getAutoDeleteLocalFilesEnable();
        Integer autoDeleteLocalFilesHours = ani.getAutoDeleteLocalFilesHours();
        if (Boolean.TRUE.equals(autoDeleteLocalFilesEnable)) {
            Assert.notNull(autoDeleteLocalFilesHours, "自动删除文件延时不能为空");
            Assert.isTrue(autoDeleteLocalFilesHours > 0, "自动删除文件延时必须大于0小时");
        }

        if (Objects.isNull(ani.getRssDownloadRuleName())) {
            ani.setRssDownloadRuleName("");
        }
    }


    /**
     * 获取蜜柑的bangumiId
     *
     * @param ani
     * @return
     */
    public static String getBangumiId(Ani ani) {
        String url = ani.getUrl();
        if (StrUtil.isBlank(url)) {
            return "";
        }
        Map<String, String> decodeParamMap = HttpUtil.decodeParamMap(url, StandardCharsets.UTF_8);
        return decodeParamMap.get("bangumiId");
    }


    public static Ani createAni() {
        return createAni(ConfigUtil.CONFIG);
    }

    public static Ani createAni(Config config) {
        Ani newAni = new Ani();
        return newAni
                .setId(UUID.randomUUID().toString())
                .setMikanTitle("")
                .setStandbyRssList(new ArrayList<>())
                .setOffset(0)
                .setOffsetScope(Ani.OFFSET_SCOPE_BOTH)
                .setReleaseDate(new DateTime())
                .setEnable(true)
                .setOva(false)
                .setScore(0.0)
                .setLastDownloadTime(0L)
                .setLastRssCheckTime(0L)
                .setCustomRssScheduleEnable(false)
                .setRssScheduleWeeks(new ArrayList<>())
                .setRssScheduleTime("20:00")
                .setLastRssScheduleTriggerTime(0L)
                .setAutoDeleteLocalFilesEnable(true)
                .setAutoDeleteLocalFilesHours(2)
                .setAutoDeleteLocalFileRecords(new ArrayList<>())
                .setRssDownloadRuleName("")
                .setImage("")
                .setThemoviedbName("")
                .setCustomDownloadPath(false)
                .setDownloadPath("")
                .setGlobalExclude(false)
                .setCurrentEpisodeNumber(0)
                .setTotalEpisodeNumber(0)
                .setTotalEpisodeNumberLocked(false)
                .setMatch(List.of())
                .setExclude(List.of("720[Pp]", "\\d-\\d", "合集", "特别篇"))
                .setBgmUrl("")
                .setSubgroup("")
                .setCustomEpisode(config.getCustomEpisode())
                .setCustomEpisodeStr(config.getCustomEpisodeStr())
                .setCustomEpisodeGroupIndex(config.getCustomEpisodeGroupIndex())
                .setOmit(true)
                .setDownloadNew(false)
                .setNotDownload(new ArrayList<>())
                .setRuleRevision(0L)
                .setTorrentBans(new ArrayList<>())
                .setTmdb(
                        new Tmdb()
                                .setId("")
                                .setName("")
                                .setDate(new Date())
                )
                .setUpload(config.getUpload())
                .setProcrastinating(true)
                .setCustomRenameTemplate(config.getRenameTemplate())
                .setCustomRenameTemplateEnable(false)
                .setMessage(true)
                .setCustomUploadPathTarget("")
                .setCustomUploadEnable(false)
                .setCustomTags(new ArrayList<>())
                .setCustomTagsEnable(false);
    }


}
