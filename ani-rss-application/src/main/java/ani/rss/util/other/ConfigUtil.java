package ani.rss.util.other;

import ani.rss.commons.FileUtils;
import ani.rss.commons.URLUtils;
import ani.rss.entity.Config;
import ani.rss.entity.Login;
import ani.rss.entity.NotificationConfig;
import ani.rss.entity.RssDownloadRuleTemplate;
import ani.rss.enums.BgmTokenTypeEnum;
import ani.rss.enums.SortTypeEnum;
import ani.rss.state.LocalFiles;
import ani.rss.state.Settings;
import ani.rss.util.basic.LogUtil;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.bean.DynaBean;
import cn.hutool.core.bean.copier.CopyOptions;
import cn.hutool.core.date.DatePattern;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.lang.func.Func1;
import cn.hutool.core.lang.func.LambdaUtil;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.util.ArrayUtil;
import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.SecureUtil;
import cn.hutool.system.OsInfo;
import cn.hutool.system.SystemUtil;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.io.IOException;
import java.io.File;
import java.io.OutputStream;
import java.util.*;

@Slf4j
public class ConfigUtil {

    public static final Config CONFIG = defaults();
    public static final String FILE_NAME = "config.v2.json";

    /*
      默认配置
     */
    public static Config defaults() {
        String rootPath = "/Media";

        OsInfo osInfo = SystemUtil.getOsInfo();
        if (osInfo.isMac()) {
            rootPath = FileUtil.getUserHomePath() + "/Movies";
        }

        String downloadPath = FileUtils.getAbsolutePath(new File(rootPath + "/番剧"));
        String ovaDownloadPath = FileUtils.getAbsolutePath(new File(rootPath + "/剧场版"));
        String completedPath = FileUtils.getAbsolutePath(new File(rootPath + "/已完结番剧"));

        String downloadPathTemplate = StrFormatter.format("{}/${title}/Season ${season}", downloadPath);
        String ovaDownloadPathTemplate = StrFormatter.format("{}/${title}", ovaDownloadPath);
        String completedPathTemplate = StrFormatter.format("{}/${title}/Season ${season}", completedPath);

        String password = SecureUtil.md5("admin");

        String notificationTemplate = """
                ${emoji}${emoji}${emoji}
                事件类型: ${action}
                标题: ${title}
                评分: ${score}
                TMDB: ${tmdburl}
                TMDB标题: ${themoviedbName}
                BGM: ${bgmUrl}
                季: ${season}
                集: ${episode}
                字幕组: ${subgroup}
                进度: ${currentEpisodeNumber}/${totalEpisodeNumber}
                首播:  ${year}年${month}月${date}日
                事件: ${text}
                下载位置: ${downloadPath}
                TMDB集标题: ${episodeTitle}
                ${emoji}${emoji}${emoji}
                """;

        String apiKey = RandomUtil.randomString(64).toLowerCase();

        Map<String, String> env = System.getenv();

        String downloadToolType = env.getOrDefault("DOWNLOAD_TOOL_TYPE", "qBittorrent");
        String downloadToolHost = env.getOrDefault("DOWNLOAD_TOOL_HOST", "");
        String downloadToolUsername = env.getOrDefault("DOWNLOAD_TOOL_USERNAME", "");
        String downloadToolPassword = env.getOrDefault("DOWNLOAD_TOOL_PASSWORD", "");

        String proxyList = """
                mikanani.me
                mikanime.tv
                nyaa.si
                acg.rip
                google.com
                tmdb.org
                themoviedb.org
                anilist.co
                wushuo.top
                bgm.tv
                raw.githubusercontent.com
                github.com
                telegram.org
                """;

        return new Config().setRssSleepMinutes(15)
                .setMikanHost("https://mikanani.me")
                .setTmdbApi("https://api.themoviedb.org")
                .setTmdbApiKey("")
                .setTmdbAnime(true)
                .setRenameSleepSeconds(10)
                .setRename(true)
                .setRss(true)
                .setRssTimeout(20)
                .setRssDownloadRuleTemplates(new ArrayList<>())
                .setCustomTags(new ArrayList<>())
                .setDelayedDownload(0)
                .setFileExist(false)
                .setAwaitStalledUP(true)
                .setDelete(false)
                .setDeleteStandbyRSSOnly(false)
                .setOffset(false)
                .setTitleYear(false)
                .setAutoDisabled(false)
                .setDownloadPathTemplate(downloadPathTemplate)
                .setOvaDownloadPathTemplate(ovaDownloadPathTemplate)
                .setDownloadToolHost(downloadToolHost)
                .setDownloadToolType(downloadToolType)
                .setDownloadRetry(3)
                .setDownloadToolUsername(downloadToolUsername)
                .setDownloadToolPassword(downloadToolPassword)
                .setQbUseDownloadPath(false)
                .setRatioLimit(-2)
                .setSeedingTimeLimit(-2)
                .setInactiveSeedingTimeLimit(-2)
                .setSkip5(true)
                .setStandbyRss(false)
                .setCoexist(false)
                .setLogsMax(128)
                .setDebug(false)
                .setProcrastinatingMasterOnly(true)
                .setProxy(false)
                .setProxyHost("")
                .setProxyPort(8080)
                .setProxyUsername("")
                .setProxyPassword("")
                .setDownloadCount(0)
                .setLogin(new Login()
                        .setUsername("admin")
                        .setPassword(password)
                )
                .setMultiLoginForbidden(true)
                .setLoginEffectiveHours(3)
                .setExclude(List.of("720[Pp]", "\\d-\\d", "合集", "特别篇"))
                .setImportExclude(false)
                .setEnabledExclude(false)
                .setTmdb(false)
                .setBgmJpName(false)
                .setTmdbId(false)
                .setTmdbLanguage("zh-CN")
                .setTmdbRomaji(false)
                .setIpWhitelist(false)
                .setIpWhitelistStr("")
                .setShowPlaylist(true)
                .setOmit(true)
                .setBgmToken("")
                .setBgmTokenType(BgmTokenTypeEnum.INPUT)
                .setBgmAppID("")
                .setBgmAppSecret("")
                .setBgmRefreshToken("")
                .setBgmRedirectUri("")
                .setApiKey("")
                .setWeekShow(true)
                .setScoreShow(true)
                .setDownloadNew(false)
                .setInnerIP(false)
                .setRenameTemplate("[${subgroup}] ${title} S${seasonFormat}E${episodeFormat}")
                .setRenameDelYear(false)
                .setRenameDelTmdbId(false)
                .setPriorityKeywordsEnable(false)
                .setPriorityKeywords(new ArrayList<>())
                .setVerifyLoginIp(false)
                .setAutoTrackersUpdate(false)
                .setTrackersUpdateUrls("https://cf.trackerslist.com/best.txt")
                .setAutoUpdate(false)
                .setVersion("")
                .setBgmImage("large")
                .setCustomCss("")
                .setCustomJs("")
                .setCustomEpisode(false)
                .setCustomEpisodeStr(RenameUtil.REG_STR)
                .setCustomEpisodeGroupIndex(2)
                .setProvider("115 Cloud")
                .setUpload(true)
                .setUpLimit(0L)
                .setDlLimit(0L)
                .setExpirationTime(0L)
                .setOutTradeNo("")
                .setTryOut(false)
                .setVerifyExpirationTime(false)
                .setProcrastinating(false)
                .setProcrastinatingDay(14)
                .setGithub("None")
                .setGithubToken("")
                .setCustomGithub(false)
                .setCustomGithubUrl("")
                .setAlistRefresh(false)
                .setAlistRefreshDelayed(0L)
                .setUpdateTotalEpisodeNumber(false)
                .setForceUpdateTotalEpisodeNumber(false)
                .setAlistDownloadTimeout(60)
                .setAlistDownloadRetryNumber(5L)
                .setConfigBackup(false)
                .setConfigBackupDay(7)
                .setShowLastDownloadTime(false)
                .setCompleted(false)
                .setCompletedPathTemplate(completedPathTemplate)
                .setNotificationTemplate(notificationTemplate)
                .setNotificationConfigList(new ArrayList<>())
                .setApiKey(apiKey)
                .setCopyMasterToStandby(false)
                .setSortType(SortTypeEnum.SCORE)
                .setTmdbIdPlexMode(false)
                .setProxyList(proxyList)
                .setScrape(false)
                .setReplace(false)
                .setMaxFileNameLength(0)
                .setLimitLoginAttempts(true)
                .setReverseProxyTrustIpList(List.of("127.0.0.1"))
                .setReverseProxyTrustIpListEnabled(false)
                .setSubtitleIndependentFolderEnabled(false)
                .setSubtitleIndependentFolderName("Subs")
                .setUuid(UUID.randomUUID().toString());
    }

    /**
     * 获取设置文件夹
     *
     * @return
     */
    public static File getConfigDir() {
        Map<String, String> env = System.getenv();
        if (env.containsKey("CONFIG")) {
            return new File(env.get("CONFIG"));
        }

        File file = new File("config").getAbsoluteFile();

        if (file.exists()) {
            return file;
        }

        OsInfo osInfo = SystemUtil.getOsInfo();

        if (osInfo.isWindows() || osInfo.isMac()) {
            file = new File(FileUtil.getUserHomePath() + "/ani-rss");
        }

        return file;
    }

    /**
     * 获取设置文件
     *
     * @return
     */
    public static File getConfigFile() {
        File configDir = getConfigDir();
        return new File(configDir + File.separator + FILE_NAME);
    }

    /**
     * 加载设置
     */
    public static void load() throws IOException {
        Settings.Batch batch = Settings.load(getConfigDir().toPath(), new LinkedHashSet<>());
        if (batch.legacy()) throw new IOException("旧配置尚未转换");
        BeanUtil.copyProperties(batch.config(), CONFIG);
        AniUtil.ANI_LIST.clear();
        AniUtil.ANI_LIST.addAll(batch.subscriptions());
        LogUtil.loadLogback();
        TorrentUtil.load();
    }

    public static void sync() {
        save(CONFIG);
    }

    public static void save(Config config) {
        synchronized (LocalFiles.class) {
            Settings.channels(config, new LinkedHashSet<>());
            format(config);
            LocalFiles.live().saveConfig(config);
            if (config != CONFIG) BeanUtil.copyProperties(config, CONFIG);
            LogUtil.loadLogback();
        }
    }

    public static synchronized void backup() {
        if (!Boolean.TRUE.equals(CONFIG.getConfigBackup())) return;
        File backupDir = new File(getConfigDir(), "backup");
        String date = DateUtil.format(new Date(), DatePattern.NORM_DATE_PATTERN);
        File backupFile = new File(backupDir, date + ".zip");
        if (backupFile.exists()) return;
        try {
            Files.createDirectories(backupDir.toPath());
            var temp = Files.createTempFile(backupDir.toPath(), date, ".part");
            try {
                try (OutputStream out = Files.newOutputStream(temp)) {
                    backup(out);
                }
                Files.move(temp, backupFile.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
            clearBackup();
        } catch (IOException e) {
            log.error("备份失败 {}", backupFile.getName(), e);
        }
    }

    public static void backup(OutputStream outputStream) throws IOException {
        LocalFiles.live().snapshot(outputStream);
    }

    /**
     * 清理备份
     */
    public static synchronized void clearBackup() {
        Integer configBackupDay = CONFIG.getConfigBackupDay();

        // 过期时间
        long expirationTime = DateUtil.offsetDay(new Date(), -configBackupDay).getTime();

        File configDir = getConfigDir();
        File backupDir = new File(configDir + "/backup");
        if (!backupDir.exists()) {
            return;
        }

        File[] files = FileUtils.listFiles(backupDir);
        if (ArrayUtil.isEmpty(files)) {
            return;
        }

        for (File file : files) {
            if (file.isDirectory()) {
                continue;
            }
            String extName = FileUtil.extName(file);
            if (!"zip".equals(extName)) {
                continue;
            }
            String mainName = FileUtil.mainName(file);
            try {
                long time = DateUtil.parse(mainName, DatePattern.NORM_DATE_PATTERN).getTime();
                if (time > expirationTime) {
                    continue;
                }
                log.info("{} 备份已过期, 自动删除", file.getName());
                FileUtil.del(file);
            } catch (Exception e) {
                log.error(e.getMessage(), e);
            }
        }
    }

    /**
     * 处理设置内的url与文件路径标准
     *
     * @param config
     */
    public static void format(Config config) {
        formatPath(config);
        formatUrl(config);

        String messageTemplate = config.getNotificationTemplate();
        config.setNotificationTemplate(messageTemplate.trim());

        NotificationConfig newNotificationConfig = NotificationConfig.createNotificationConfig();

        List<NotificationConfig> notificationConfigList = config.getNotificationConfigList();
        if (Objects.isNull(notificationConfigList)) {
            notificationConfigList = new ArrayList<>();
            config.setNotificationConfigList(notificationConfigList);
        }

        List<RssDownloadRuleTemplate> rssDownloadRuleTemplates = config.getRssDownloadRuleTemplates();
        if (Objects.isNull(rssDownloadRuleTemplates)) {
            rssDownloadRuleTemplates = new ArrayList<>();
            config.setRssDownloadRuleTemplates(rssDownloadRuleTemplates);
        }

        CopyOptions copyOptions = CopyOptions
                .create()
                .setIgnoreNullValue(true)
                // 禁止覆盖模式 仅补全null值
                .setOverride(false);

        for (NotificationConfig notificationConfig : notificationConfigList) {
            BeanUtil.copyProperties(newNotificationConfig, notificationConfig, copyOptions);
        }

        RssDownloadRuleTemplate newTemplate = new RssDownloadRuleTemplate()
                .setName("")
                .setEnable(true)
                .setUseRegex(true)
                .setMustContain("")
                .setMustNotContain("");
        for (RssDownloadRuleTemplate template : rssDownloadRuleTemplates) {
            BeanUtil.copyProperties(newTemplate, template, copyOptions);
        }
    }

    /**
     * 处理url
     *
     * @param config
     */
    public static void formatUrl(Config config) {
        List<Func1<Config, String>> func1List = List.of(
                Config::getDownloadToolHost,
                Config::getMikanHost,
                Config::getTmdbApi,
                Config::getCustomGithubUrl
        );

        DynaBean dynaBean = DynaBean.create(config);

        for (Func1<Config, String> func1 : func1List) {
            String fieldName = LambdaUtil.getFieldName(func1);
            String v = func1.callWithRuntimeException(config);
            v = URLUtils.getUrlStr(v);
            dynaBean.set(fieldName, v);
        }
    }

    /**
     * 处理文件路径
     *
     * @param config
     */
    public static void formatPath(Config config) {
        List<Func1<Config, String>> func1List = List.of(
                Config::getDownloadPathTemplate,
                Config::getOvaDownloadPathTemplate,
                Config::getCompletedPathTemplate
        );

        DynaBean dynaBean = DynaBean.create(config);

        for (Func1<Config, String> func1 : func1List) {
            String fieldName = LambdaUtil.getFieldName(func1);
            String v = func1.callWithRuntimeException(config);
            if (StrUtil.isBlank(v)) {
                continue;
            }
            v = FileUtils.getAbsolutePath(v);
            dynaBean.set(fieldName, v);
        }
    }

}
