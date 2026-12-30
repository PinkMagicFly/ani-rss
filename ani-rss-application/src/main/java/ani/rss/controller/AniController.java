package ani.rss.controller;

import ani.rss.state.Activity;
import ani.rss.commons.GsonStatic;
import ani.rss.service.EpisodePlan;
import com.google.gson.JsonObject;
import ani.rss.state.DownloadRules;
import ani.rss.state.LocalFiles;
import ani.rss.state.SubscriptionRules;
import ani.rss.annotation.Auth;
import ani.rss.commons.ExceptionUtils;
import ani.rss.commons.FileUtils;
import ani.rss.commons.PinyinUtils;
import ani.rss.dto.IdDTO;
import ani.rss.dto.ImportAniDataDTO;
import ani.rss.dto.RssToAniDTO;
import ani.rss.entity.*;
import ani.rss.entity.web.Result;
import ani.rss.enums.SortTypeEnum;
import ani.rss.service.AniService;
import ani.rss.service.ClearService;
import ani.rss.service.DownloadService;
import ani.rss.service.PreviewService;
import ani.rss.service.RssSchedule;
import ani.rss.task.RssTask;
import ani.rss.util.other.*;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.comparator.PinyinComparator;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.lang.UUID;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.URLUtil;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.util.*;
import java.util.function.ToLongFunction;

@Slf4j
@RestController
public class AniController extends BaseController {

    @Resource
    private AniService aniService;

    @Resource
    private ClearService clearService;

    @Resource
    private DownloadService downloadService;

    @Auth
    @Operation(summary = "添加订阅")
    @PostMapping("/addAni")
    public Result<Void> addAni(@RequestBody Ani ani) {
        synchronized (AniUtil.class) {
            ani.setTitle(ani.getTitle().trim())
                    .setUrl(ani.getUrl().trim());
            AniUtil.verify(ani);

            if (ani.getUpload() == null) ani.setUpload(ConfigUtil.CONFIG.getUpload());
            if (ani.getMessage() == null) ani.setMessage(true);
            ani.setTracking(null).setRssChecks(Map.of()).setLastRssCheckTime(0L).setLastRssScheduleTriggerTime(0L);
            SubscriptionRules.initialize(ani);
            Optional<Ani> first = AniUtil.ANI_LIST.stream()
                    .filter(it -> it.getId().equals(ani.getId()))
                    .findFirst();

            if (first.isPresent()) {
                return Result.error("此订阅已存在");
            }

            first = AniUtil.ANI_LIST.stream()
                    .filter(it -> it.getTitle().equals(ani.getTitle()) && it.getSeason().equals(ani.getSeason()))
                    .findFirst();

            String title = ani.getTitle();
            Integer season = ani.getSeason();

            List<Ani> next = new ArrayList<>(AniUtil.ANI_LIST);
            if (first.isPresent()) {
                Config config = ConfigUtil.CONFIG;
                Boolean replace = config.getReplace();
                if (replace) {
                    DownloadRules.replace(first.get(), ani);
                    next.remove(first.get());
                    log.info("自动替换 {} 第{}季", title, season);
                } else {
                    return Result.error("订阅标题重复");
                }
            }

            if (first.isEmpty()) ani.setTracking(new EpisodeTracking().setSeason(season)
                    .setOva(ani.getOva()).setFirstFeed(true));
            next.add(ani);
            AniUtil.replaceSubscriptions(next);
            RssTask.wakeUp();
            Boolean enable = ani.getEnable();
            if (enable) {
                RssTask.submit(downloadService, new RssSchedule.Request(ani, false));
            }
            log.info("添加订阅 {} {}", title, ani.getId());

            return Result.success("添加订阅成功");
        }
    }

    @Auth
    @Operation(summary = "批量修改预览禁下规则")
    @PostMapping("/downloadRules")
    public Result<DownloadRules.Snapshot> downloadRules(@RequestBody DownloadRules.Request request)
            throws java.sql.SQLException {
        return Result.success(DownloadRules.update(request));
    }

    @Auth
    @Operation(summary = "修改订阅")
    @PostMapping("/setAni")
    public Result<Void> setAni(@RequestBody Ani ani) {
        synchronized (AniUtil.class) {
            ani.setTitle(ani.getTitle().trim())
                    .setUrl(ani.getUrl().trim());
            AniUtil.verify(ani);
            Optional<Ani> first = AniUtil.ANI_LIST.stream()
                    .filter(it -> !it.getId().equals(ani.getId()))
                    .filter(it -> it.getTitle().equals(ani.getTitle()) && it.getSeason().equals(ani.getSeason()))
                    .findFirst();
            if (first.isPresent()) {
                return Result.error("订阅标题重复");
            }

            first = AniUtil.ANI_LIST.stream()
                    .filter(it -> it.getId().equals(ani.getId()))
                    .findFirst();
            if (first.isEmpty()) {
                return Result.error("修改失败");
            }
            SubscriptionRules.edit(first.get(), ani);
            if (ani.getTotalEpisodeNumberLocked() == null)
                ani.setTotalEpisodeNumberLocked(first.get().getTotalEpisodeNumberLocked());
            if (ani.getUpload() == null) ani.setUpload(first.get().getUpload());
            if (ani.getMessage() == null) ani.setMessage(first.get().getMessage());
            HttpServletRequest request = Global.REQUEST.get();
            String move = request.getParameter("move");
            Ani previous = ObjectUtil.clone(first.get());
            String[] ignoreProperties = {"currentEpisodeNumber", "lastDownloadTime", "lastRssCheckTime", "lastRssScheduleTriggerTime", "rssChecks"};
            synchronized (LocalFiles.class) {
                BeanUtil.copyProperties(ani, first.get(), ignoreProperties);
                try {
                    AniUtil.sync();
                } catch (RuntimeException failed) {
                    BeanUtil.copyProperties(previous, first.get());
                    throw failed;
                }
                File oldDir = TorrentUtil.torrentDirectory(ConfigUtil.getConfigDir(), previous);
                File newDir = TorrentUtil.torrentDirectory(ConfigUtil.getConfigDir(), first.get());
                if (!oldDir.equals(newDir) && oldDir.exists() && !newDir.exists()) {
                    FileUtil.mkdir(newDir.getParentFile());
                    FileUtil.move(oldDir, newDir, false);
                }
            }
            if (Boolean.parseBoolean(move)) {
                Ani get = previous;
                Activity.submit(() -> {
                    String downloadPath = downloadService.getDownloadPath(get);
                    String newDownloadPath = downloadService.getDownloadPath(ani);
                    Boolean login = TorrentUtil.login();
                    List<TorrentsInfo> torrentsInfos = new ArrayList<>();
                    if (login) {
                        torrentsInfos = TorrentUtil.getTorrentsInfos();
                    }
                    if (downloadPath.equals(newDownloadPath)) {
                        // 位置未发生改变
                        return;
                    }

                    File downloadPathFile = new File(downloadPath);

                    for (TorrentsInfo torrentsInfo : torrentsInfos) {
                        String downloadDir = torrentsInfo.getDownloadDir();
                        if (!downloadDir.equals(downloadPath)) {
                            // 旧位置不相同
                            continue;
                        }
                        // 修改保存位置
                        TorrentUtil.setSavePath(torrentsInfo, newDownloadPath);
                    }
                    if (!downloadPathFile.exists()) {
                        return;
                    }
                    if (downloadPathFile.isFile()) {
                        return;
                    }
                    if (!torrentsInfos.isEmpty()) {
                        ThreadUtil.sleep(3000);
                    }
                    try {
                        FileUtil.mkdir(newDownloadPath);
                        File[] files = FileUtils.listFiles(downloadPath);
                        for (File oldFile : files) {
                            log.info("移动文件 {} ==> {}", oldFile, newDownloadPath);
                            FileUtil.move(oldFile, new File(newDownloadPath), true);
                        }
                        FileUtil.del(downloadPath);
                        clearService.clearParentFile(downloadPath);
                    } catch (Exception e) {
                        log.error(ExceptionUtils.getMessage(e), e);
                    }
                });
            }
            RssTask.wakeUp();

            log.info("修改订阅 {} {}", ani.getTitle(), ani.getId());
            return Result.success("修改成功");
        }
    }

    @Auth
    @Operation(summary = "删除订阅")
    @PostMapping("/deleteAni")
    public Result<Void> deleteAni(@RequestBody List<String> ids,
                                  @RequestParam("deleteFiles") Boolean deleteFiles) {
        synchronized (AniUtil.class) {
            Assert.notEmpty(ids, "未选择订阅");
            List<Ani> anis = AniUtil.ANI_LIST.stream()
                    .filter(it -> ids.contains(it.getId()))
                    .toList();
            if (anis.isEmpty()) {
                return Result.error("删除失败");
            }
            List<Ani> next = new ArrayList<>(AniUtil.ANI_LIST);
            next.removeAll(anis);
            AniUtil.replaceSubscriptions(next);
            RssTask.wakeUp();
            Activity.submit(() -> {
                for (Ani ani : anis) {
                    synchronized (LocalFiles.class) {
                        File torrentDir = TorrentUtil.getTorrentDir(ani);
                        FileUtil.del(torrentDir);
                        clearService.clearParentFile(torrentDir);
                    }
                    log.info("删除订阅 {} {}", ani.getTitle(), ani.getId());
                }
                if (!deleteFiles) {
                    // 不删除本地文件
                    return;
                }

                List<File> files = anis
                        .stream()
                        .map(ani -> downloadService.getDownloadPath(ani))
                        .map(File::new)
                        .toList();

                Boolean login = TorrentUtil.login();
                List<TorrentsInfo> torrentsInfos = new ArrayList<>();
                if (login) {
                    torrentsInfos = TorrentUtil.getTorrentsInfos();
                }
                for (File file : files) {
                    String path = FileUtils.getAbsolutePath(file);
                    for (TorrentsInfo torrentsInfo : torrentsInfos) {
                        String downloadDir = torrentsInfo.getDownloadDir();
                        if (downloadDir.equals(path)) {
                            TorrentUtil.delete(torrentsInfo, true, true);
                        }
                    }
                    if (!file.exists()) {
                        continue;
                    }
                    ThreadUtil.sleep(3000);
                    log.info("删除 {}", file);
                    FileUtil.del(file);
                    clearService.clearParentFile(file);
                }
            });
            return Result.success("删除订阅成功");
        }
    }

    @Auth
    @Operation(summary = "订阅列表")
    @PostMapping("/listAni")
    public Result<List<JsonObject>> listAni() {
        Config config = ConfigUtil.CONFIG;

        SortTypeEnum sortType = config.getSortType();

        // 按拼音排序
        List<Ani> list = AniUtil.ANI_LIST;

        list
                .parallelStream()
                .forEach(ani -> {
                    String title = ani.getTitle();
                    String pinyin = PinyinUtils.getPinyin(title, "");
                    String pinyinInitials = PinyinUtils.getFirstLetter(title, "");

                    Date releaseDate = ani.getReleaseDate();
                    int week = 1;
                    try {
                        week = DateUtil.dayOfWeek(releaseDate);
                    } catch (Exception e) {
                        log.error("日期存在问题 {} {}", title, releaseDate);
                    }

                    ani
                            .setPinyin(pinyin)
                            .setPinyinInitials(pinyinInitials)
                            .setWeek(week);
                });

        if (sortType == SortTypeEnum.SCORE) {
            list = CollUtil.sort(list, Comparator.comparingDouble(Ani::getScore).reversed());
        }

        if (sortType == SortTypeEnum.PINYIN) {
            PinyinComparator pinyinComparator = new PinyinComparator();
            list = CollUtil.sort(list, (a, b) -> pinyinComparator.compare(a.getTitle(), b.getTitle()));
        }

        if (sortType == SortTypeEnum.DOWNLOAD_TIME) {
            list = CollUtil.sort(list, Comparator.comparingLong((ToLongFunction<Ani>) ani -> {
                Long lastDownloadTime = ani.getLastDownloadTime();
                if (lastDownloadTime == 0) {
                    return Long.MAX_VALUE;
                }
                return lastDownloadTime;
            }).reversed());
        }

        // Never echo cached feed links or accept tracking state through ordinary edits.
        return Result.success(list.stream().map(a -> {
            Ani snapshot = ObjectUtil.clone(a);
            EpisodePlan plan = null;
            try {
                plan = EpisodePlan.read(snapshot, downloadService, null, System.currentTimeMillis());
            } catch (RuntimeException error) {
                log.warn("本地进度不可用 {}", error.getClass().getSimpleName());
            }
            JsonObject row = GsonStatic.GSON.toJsonTree(snapshot.setTracking(null)).getAsJsonObject();
            if (plan != null) row.add("progressIssues", GsonStatic.GSON.toJsonTree(plan.view().rows().stream()
                    .filter(r -> switch (r.status()) {
                        case SKIP, REVIEW, OUTSIDE, WAIT, DEFERRED -> true;
                        default -> false;
                    }).toList()));
            row.addProperty("progressLabel", plan == null ? "待核对" : plan.label());
            row.addProperty("progressSummary", plan == null ? "本地进度不可用" : plan.summary());
            return row;
        }).toList());
    }

    @Auth
    @Operation(summary = "更新总集数")
    @PostMapping("/updateTotalEpisodeNumber")
    public Result<Void> updateTotalEpisodeNumber(@RequestParam("force") Boolean force, @RequestBody List<String> ids) {
        Assert.notEmpty(ids, "未选择订阅");
        Activity.submit(() -> {
            log.info("开始手动更新总集数");
            int count = 0;
            for (Ani ani : AniUtil.ANI_LIST) {
                String id = ani.getId();
                if (!ids.contains(id)) {
                    continue;
                }
                BgmInfo bgmInfo;
                try {
                    bgmInfo = BgmUtil.getBgmInfo(ani);
                } catch (Exception e) {
                    log.warn("{} Bangumi 资料更新失败，保留原值，请手动核对", ani.getTitle());
                    continue;
                }
                Boolean b = aniService.updateTotalEpisodeNumber(ani, bgmInfo, force);
                if (b) {
                    count++;
                }
            }
            AniUtil.sync();
            log.info("手动更新总集数完成 共更新{}条订阅", count);
        });
        return Result.success("已开始更新总集数");
    }

    @Auth
    @Operation(summary = "批量 启用/禁用 订阅")
    @PostMapping("/batchEnable")
    public Result<Void> batchEnable(@RequestParam("value") Boolean value, @RequestBody List<String> ids) {
        Assert.notEmpty(ids, "未选择订阅");
        synchronized (AniUtil.class) {
            for (Ani ani : AniUtil.ANI_LIST) {
                if (ids.contains(ani.getId())) ani.setEnable(value);
            }
            AniUtil.sync();
        }
        RssTask.wakeUp();
        return Result.success("修改完成");
    }

    @Auth
    @Operation(summary = "刷新全部订阅")
    @PostMapping("/refreshAll")
    public Result<Void> refreshAll() {
        // 未传Body, 刷新所有订阅
        RssTask.refreshAll(downloadService);
        return Result.success("已开始刷新RSS");
    }

    @Auth
    @Operation(summary = "刷新订阅")
    @PostMapping("/refreshAni")
    public Result<Void> refreshAni(@RequestBody IdDTO dto) {
        Optional<Ani> first = AniUtil.ANI_LIST.stream()
                .filter(it -> it.getId().equals(dto.getId()))
                .findFirst();
        if (first.isEmpty()) {
            return Result.error("修改失败");
        }
        Ani downloadAni = first.get();
        if (!Boolean.TRUE.equals(downloadAni.getEnable())) return Result.error("订阅未启用");
        RssTask.submit(downloadService, new RssSchedule.Request(downloadAni, true));
        return Result.success("已开始刷新RSS {}", downloadAni.getTitle());
    }

    @Auth
    @Operation(summary = "将RSS转换为订阅")
    @PostMapping("/rssToAni")
    public Result<Ani> rssToAni(@RequestBody RssToAniDTO dto) {
        String url = dto.getUrl();
        String type = dto.getType();
        String bgmUrl = dto.getBgmUrl();
        Assert.notBlank(url, "RSS地址 不能为空");
        if (!ReUtil.contains("http(s*)://", url)) {
            url = "https://" + url;
        }
        url = URLUtil.decode(url, "utf-8");
        try {
            List<String> notes = new ArrayList<>();
            Ani newAni = AniUtil.getAni(url, type, bgmUrl, dto.getTmdbUrl(), dto.getTitle(), notes);
            Result<Ani> result = Result.success(newAni);
            if (!notes.isEmpty()) result.setMessage(String.join("。", notes));
            return result;
        } catch (SubscriptionMetadata.InputError e) {
            return Result.error(e.getMessage());
        } catch (Exception e) {
            log.warn("RSS 解析失败 {}", e.getClass().getSimpleName());
            return Result.error("RSS 解析失败，请核对订阅资料");
        }
    }

    @Auth
    @Operation(summary = "预览订阅")
    @PostMapping("/previewAni")
    public Result<Map<String, Object>> previewAni(@RequestBody Ani ani,
                                                   @RequestParam(value = "sourceId", required = false) String sourceId) {
        return Result.success(PreviewService.preview(ani, sourceId, downloadService));
    }

    @Auth
    @Operation(summary = "获取订阅的下载位置")
    @PostMapping("/downloadPath")
    public Result<Map<String, Object>> downloadPath(@RequestBody Ani ani) {
        String downloadPath = downloadService.getDownloadPath(ani);

        boolean change = false;
        Optional<Ani> first = AniUtil.ANI_LIST.stream()
                .filter(it -> it.getId().equals(ani.getId()))
                .findFirst();
        if (first.isPresent()) {
            Ani oldAni = ObjectUtil.clone(first.get());
            // 只在名称改变时移动
            oldAni.setSeason(ani.getSeason());
            String oldDownloadPath = downloadService.getDownloadPath(oldAni);
            change = !downloadPath.equals(oldDownloadPath);
        }

        Map<String, Object> map = Map.of(
                "change", change,
                "downloadPath", downloadPath
        );
        return Result.success(map);
    }

    @Auth
    @Operation(summary = "导入订阅")
    @PostMapping("/importAni")
    public Result<Void> importAni(@RequestBody ImportAniDataDTO dto) {
        synchronized (AniUtil.class) {
            List<Ani> aniList = dto.getAniList();
            if (aniList.isEmpty()) {
                return Result.error("导入列表为空");
            }

            ImportAniDataDTO.Conflict conflict = dto.getConflict();

            List<Ani> next = new ArrayList<>(AniUtil.ANI_LIST);
            for (Ani ani : aniList) {
                AniUtil.verify(ani);

                String title = ani.getTitle();
                int season = ani.getSeason();
                Optional<Ani> first = next.stream()
                        .filter(it -> it.getTitle().equals(title) && it.getSeason() == season)
                        .findFirst();

                if (first.isEmpty()) {
                    String image = ani.getImage();
                    String cover = AniUtil.saveJpg(image);
                    ani.setCover(cover)
                            .setId(UUID.fastUUID().toString());
                    if (ani.getUpload() == null) ani.setUpload(false);
                    if (ani.getMessage() == null) ani.setMessage(false);
                    ani.setTracking(null).setRssChecks(Map.of());
                    SubscriptionRules.initialize(ani);
                    next.add(ani);
                    continue;
                }

                if (conflict == ImportAniDataDTO.Conflict.SKIP) {
                    log.info("存在冲突，已跳过 {} 第{}季", title, season);
                    continue;
                }

                log.info("存在冲突，已替换 {} 第{}季", title, season);
                String image = ani.getImage();
                String cover = AniUtil.saveJpg(image);
                ani.setCover(cover);

                SubscriptionRules.preserve(first.get(), ani);
                if (ani.getTotalEpisodeNumberLocked() == null)
                    ani.setTotalEpisodeNumberLocked(first.get().getTotalEpisodeNumberLocked());
                if (ani.getUpload() == null) ani.setUpload(first.get().getUpload());
                if (ani.getMessage() == null) ani.setMessage(first.get().getMessage());
                String[] ignoreProperties = new String[]{"id", "currentEpisodeNumber", "lastDownloadTime", "lastRssCheckTime", "lastRssScheduleTriggerTime", "rssChecks"};
                Ani updated = ObjectUtil.clone(first.get());
                BeanUtil.copyProperties(ani, updated, ignoreProperties);
                next.set(next.indexOf(first.get()), updated);
            }

            AniUtil.replaceSubscriptions(next);
            RssTask.wakeUp();
            return Result.success("导入成功");
        }
    }

    @Auth
    @Operation(summary = "刷新封面")
    @PostMapping("/refreshCover")
    public Result<String> refreshCover(@RequestBody Ani ani) {
        String s = AniUtil.saveJpg(ani.getImage(), true);
        if ("cover.png".equals(s) && StrUtil.isNotBlank(ani.getCover()))
            return Result.error("封面刷新失败，保留原图，请手动核对");
        return Result.success(r -> r.setData(s));
    }

}
