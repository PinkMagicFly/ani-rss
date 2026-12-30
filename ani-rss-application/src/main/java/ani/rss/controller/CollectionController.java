package ani.rss.controller;

import ani.rss.state.DeletionGate;
import ani.rss.state.DownloadRules;

import ani.rss.annotation.Auth;
import ani.rss.service.DownloadService;
import ani.rss.state.DownloadJournal;
import ani.rss.state.StateStore;
import ani.rss.state.TorrentIdentity;
import ani.rss.util.other.AniUtil;
import jakarta.annotation.Resource;
import java.math.BigDecimal;
import java.sql.SQLException;
import ani.rss.commons.FileUtils;
import ani.rss.download.qBittorrent;
import ani.rss.entity.*;
import ani.rss.entity.web.Result;
import ani.rss.enums.StringEnum;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.RenameUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.codec.Base64;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.*;
import cn.hutool.http.HttpResponse;
import io.swagger.v3.oas.annotations.Operation;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.bittorrent.TorrentFile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@RestController
public class CollectionController extends BaseController {

    @Resource
    private DownloadService downloadService;

    @Auth
    @Operation(summary = "开始下载合集")
    @PostMapping("/startCollection")
    public Result<Void> startCollection(@RequestBody CollectionInfo collectionInfo) throws IOException {
        String torrent = collectionInfo.getTorrent();
        File tempFile = FileUtil.createTempFile();
        Base64.decodeToFile(torrent, tempFile);
        TorrentFile torrentFile;
        try {
            torrentFile = new TorrentFile(tempFile);
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            FileUtil.del(tempFile);
        }
        Ani ani = collectionInfo.getAni();
        try (var lease = DeletionGate.enter(torrentFile.getHexHash().toLowerCase(java.util.Locale.ROOT));
             var ownerLease = DeletionGate.enter(ani.getId())) {
            if (lease == null || ownerLease == null) return Result.error("正在删除");
            if (ani.getFormBatch() != null) DownloadRules.current(ani.getId());
            return submitCollection(collectionInfo, torrent, torrentFile, ani);
        }
    }

    private Result<Void> submitCollection(CollectionInfo collectionInfo, String torrent, TorrentFile torrentFile, Ani ani) throws IOException {
        String title = ani.getTitle();
        String subgroup = ani.getSubgroup();
        String downloadPath = ani.getDownloadPath();

        String name = StrFormatter.format("[{}] {} 第{}季", subgroup, title, ani.getSeason());
        List<Item> selected = preview(collectionInfo);
        if (selected.isEmpty()) return Result.error("没有可确认的合集条目");
        try {
            download(ani, selected, name, torrentFile, Base64.decode(torrent), downloadPath,
                    List.of("ANI-RSS合集下载", subgroup));
        } catch (SQLException e) {
            return Result.error("无法核对合集投递记录，请检查任务状态");
        }

        TorrentsInfo torrentsInfo = new TorrentsInfo()
                .setHash(torrentFile.getHexHash());

        Config config = ConfigUtil.CONFIG;

        List<qBittorrent.FileEntity> files = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ThreadUtil.sleep(500);
            try {
                files.addAll(qBittorrent.files(torrentsInfo, false, config));
            } catch (Exception e) {
                log.error(e.getMessage(), e);
            }
            if (!files.isEmpty()) {
                // 添加下载完成
                break;
            }
        }

        if (files.isEmpty()) return Result.error("提交待确认，请先核对 qB");
        Map<String, String> reNameMap = selected
                .stream()
                .map(item -> {
                    Optional<qBittorrent.FileEntity> fileEntity = files.stream()
                            .filter(f -> new File(f.getName()).getName().equals(new File(item.getTitle()).getName()))
                            .filter(f -> f.getSize().longValue() == item.getLength())
                            .findFirst();
                    if (fileEntity.isEmpty()) {
                        return null;
                    }
                    String oldPath = fileEntity.get().getName();
                    return item.setTitle(oldPath);
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(
                        Item::getTitle,
                        Item::getReName
                ));

        if (reNameMap.size() != selected.size()) return Result.error("已提交，文件匹配不完整，请核对 qB");
        String host = config.getDownloadToolHost();

        for (int i = 0; i < 30; i++) {
            for (qBittorrent.FileEntity file : files) {
                String oldPath = file.getName();
                String newPath = reNameMap.get(oldPath);

                if (!reNameMap.containsKey(oldPath)) {
                    if (!reNameMap.containsValue(oldPath) && file.getPriority() > 0) {
                        HttpReq.post(host + "/api/v2/torrents/filePrio")
                                .form("hash", torrentFile.getHexHash())
                                .form("id", file.getIndex())
                                .form("priority", 0)
                                .thenFunction(HttpResponse::isOk);
                    }
                    continue;
                }
                log.info("重命名 {} ==> {}", oldPath, newPath);
                HttpReq.post(host + "/api/v2/torrents/renameFile")
                        .form("hash", torrentFile.getHexHash())
                        .form("oldPath", oldPath)
                        .form("newPath", newPath)
                        .thenFunction(HttpResponse::isOk);
            }
            files.clear();
            files.addAll(qBittorrent.files(torrentsInfo, false, config));

            if (CollUtil.containsAll(files.stream()
                    .map(qBittorrent.FileEntity::getName)
                    .toList(), reNameMap.values())) {
                // 所有命名已完成
                break;
            }
            // 命名有遗漏 继续
            ThreadUtil.sleep(1000);
        }

        qBittorrent.start(torrentsInfo, config);
        return Result.success("已经开始下载合集");
    }

    @Auth
    @Operation(summary = "合集预览")
    @PostMapping("/previewCollection")
    public Result<List<Item>> previewCollection(@RequestBody CollectionInfo collectionInfo) {
        List<Item> preview = preview(collectionInfo);
        preview = CollUtil.sort(new ArrayList<>(preview), Comparator.comparingDouble(it -> {
            Double episode = it.getEpisode();
            return ObjectUtil.defaultIfNull(episode, 0.0);
        }));
        return Result.success(preview);
    }

    @Auth
    @Operation(summary = "获取合集字幕组")
    @PostMapping("/getCollectionSubgroup")
    public Result<String> getCollectionSubgroup(@RequestBody CollectionInfo collectionInfo) {
        List<Item> preview = preview(collectionInfo);
        preview = CollUtil.sort(new ArrayList<>(preview), Comparator.comparingDouble(it -> {
            Double episode = it.getEpisode();
            return ObjectUtil.defaultIfNull(episode, 0.0);
        }));
        String subgroup = "未知字幕组";
        String reg = "^\\[(.+?)]";
        for (Item item : preview) {
            String name = new File(item.getTitle()).getName();
            if (!ReUtil.contains(reg, name)) {
                continue;
            }
            subgroup = ReUtil.get(reg, name, 1);
            break;
        }

        Result<String> result = Result.success();
        result.setData(subgroup);
        return result;
    }


    public static synchronized List<Item> preview(CollectionInfo collectionInfo) {
        String torrent = collectionInfo.getTorrent();
        File tempFile = FileUtil.createTempFile();
        Base64.decodeToFile(torrent, tempFile);
        TorrentFile torrentFile;
        try {
            torrentFile = new TorrentFile(tempFile);
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            FileUtil.del(tempFile);
        }

        Ani ani = collectionInfo.getAni();
        long[] lengths = torrentFile.getLengths();
        AtomicInteger index = new AtomicInteger(0);

        List<String> match = ani.getMatch();
        List<String> exclude = ani.getExclude();
        Boolean globalExclude = ani.getGlobalExclude();
        Config config = ConfigUtil.CONFIG;
        List<String> globalExcludeList = config.getExclude();

        Function<String, String> map = s -> {
            String subgroup = ReUtil.get(StringEnum.SUBGROUP_REG_STR, s, 1);
            if (StrUtil.isBlank(subgroup)) {
                return s;
            }
            if (subgroup.equals(ani.getSubgroup())) {
                return ReUtil.get(StringEnum.SUBGROUP_REG_STR, s, 2);
            }
            return "";
        };

        return Arrays.stream(torrentFile.getFilenames())
                .map(name -> {
                    name = CharsetUtil.convert(name, "ISO-8859-1", CharsetUtil.UTF_8);
                    name = ReUtil.replaceAll(name, "[\\\\/]$", "");
                    name = name.replace("\\", "/");
                    Item item = new Item();
                    return item.setTitle(name)
                            .setLength(lengths[index.getAndIncrement()]);
                })
                .filter(item -> {
                    String name = item.getTitle();

                    if (name.startsWith("_____padding_file_") && name.contains("BitComet")) {
                        return false;
                    }

                    // 排除
                    if (!exclude.isEmpty()) {
                        if (exclude.stream().map(map).filter(StrUtil::isNotBlank).anyMatch(s -> ReUtil.contains(s, name))) {
                            return false;
                        }
                    }

                    // 匹配
                    if (!match.isEmpty()) {
                        if (match.stream().map(map).filter(StrUtil::isNotBlank).anyMatch(s -> !ReUtil.contains(s, name))) {
                            return false;
                        }
                    }

                    // 全局排除
                    if (globalExclude) {
                        return globalExcludeList.stream().map(map).filter(StrUtil::isNotBlank).noneMatch(s -> ReUtil.contains(s, name));
                    }
                    return true;
                })
                .map(item -> {
                    long length = item.getLength();

                    Double l = length / 1024.0 / 1024;

                    String size = NumberUtil.decimalFormat("0.00", l) + "MB";

                    item
                            .setSize(size)
                            .setSubgroup(ani.getSubgroup());

                    RenameUtil.rename(ani, item);

                    String reName = item.getReName();

                    if (StrUtil.isBlank(reName)) {
                        return null;
                    }

                    String title = item.getTitle();

                    String extName = FileUtil.extName(title);

                    if (FileUtils.isSubtitleFormat(extName)) {
                        String lang = FileUtil.extName(FileUtil.mainName(title));
                        if (StrUtil.isNotBlank(lang)) {
                            reName += "." + lang;
                        }
                    }

                    reName = reName + "." + extName;

                    return item.setReName(reName)
                            .setLength(length);
                })
                .filter(Objects::nonNull)
                .toList();
    }

    private Ani checkCollection(Ani draft, String hash, List<Item> selected, int fileCount,
                                Set<String> owners) {
        Ani owner = null;
        for (Ani current : AniUtil.ANI_LIST) {
            if (current.getTorrentBans().stream().anyMatch(ban -> hash.equals(ban.infoHash())))
                throw new IllegalArgumentException("已跳过，合集种子已禁止");
            boolean related = owners.contains(current.getId()) || current.getId().equals(draft.getId())
                    || current.getSeason().equals(draft.getSeason()) && (current.getTitle().equalsIgnoreCase(draft.getTitle().trim())
                    || StrUtil.isNotBlank(current.getBgmUrl()) && current.getBgmUrl().equals(draft.getBgmUrl()))
                    || downloadService.getDownloadPath(current, ConfigUtil.CONFIG, true)
                        .equals(FileUtils.getAbsolutePath(draft.getDownloadPath()));
            if (!related) continue;
            if (owner != null) throw new IllegalArgumentException("合集归属冲突，请核对");
            DeletionGate.check(current.getId());
            owner = current;
            if (current.getTorrentBans().stream().anyMatch(b -> TorrentIdentity.hash(b.infoHash()) == null))
                throw new IllegalArgumentException("存在待核对的种子禁令");
            if (current.getNotDownload().isEmpty() && current.getEpisodeBans().isEmpty()) continue;
            if (selected.size() != fileCount) throw new IllegalArgumentException("无法排除合集内受禁文件");
            for (Item item : selected) {
                item.setInfoHash(hash);
                // Check both the proposed collection mapping and the saved subscription's mapping.
                // A different offset in the collection form must not evade an existing episode ban.
                Double raw = item.getSourceEpisode();
                if (raw == null || DownloadJournal.reason(current, item) != DownloadJournal.Reason.ALLOW)
                    throw new IllegalArgumentException("已跳过，包含受禁集或集号不明确");
                int offset = current.getOva() ? 0 : current.getOffset();
                double filename = Ani.OFFSET_SCOPE_EPISODE.equals(current.getOffsetScope()) ? raw : raw + offset;
                Item mapped = new Item().setInfoHash(hash).setSourceEpisode(raw)
                        .setOffsetSnapshot(offset).setEpisode(filename);
                if (DownloadJournal.reason(current, mapped) != DownloadJournal.Reason.ALLOW)
                    throw new IllegalArgumentException("已跳过，按订阅偏移映射到受禁集");
            }
        }
        return owner;
    }

    private void download(Ani draft, List<Item> selected, String name, TorrentFile torrent,
                          byte[] bytes, String savePath, List<String> tags) throws SQLException {
        Config config = ConfigUtil.CONFIG;
        String host = config.getDownloadToolHost();
        String download = config.getDownloadToolType();
        Assert.isTrue("qBittorrent".equals(download), "合集下载暂时只支持 qBittorrent");

        Assert.isTrue(TorrentUtil.login(), "下载器登录失败");

        Integer ratioLimit = config.getRatioLimit();
        Integer seedingTimeLimit = config.getSeedingTimeLimit();
        Integer inactiveSeedingTimeLimit = config.getInactiveSeedingTimeLimit();

        Long upLimit = config.getUpLimit() * 1024;
        Long dlLimit = config.getDlLimit() * 1024;

        Boolean qbUseDownloadPath = config.getQbUseDownloadPath();

        String hash = TorrentIdentity.hash(torrent.getHexHash());
        Assert.notNull(hash, "合集身份待核对");
        var request = HttpReq.post(host + "/api/v2/torrents/add")
                .form("torrents", bytes, hash + ".torrent")
                .form("addToTopOfQueue", false)
                .form("autoTMM", false)
                .form("category", "")
                .form("contentLayout", "Original")
                .form("dlLimit", dlLimit)
                .form("firstLastPiecePrio", false)
                .form("paused", true)
                .form("stopped", true)
                .form("rename", name)
                .form("savepath", savePath)
                .form("sequentialDownload", false)
                .form("skip_checking", false)
                .form("stopCondition", "None")
                .form("upLimit", upLimit)
                .form("useDownloadPath", qbUseDownloadPath)
                .form("tags", CollUtil.join(tags, ","))
                .form("ratioLimit", ratioLimit)
                .form("seedingTimeLimit", seedingTimeLimit)
                .form("inactiveSeedingTimeLimit", inactiveSeedingTimeLimit);
        StateStore store = DownloadJournal.store();
        if (qBittorrent.present(host, hash)) {
            store.clearCollectionIntent(hash);
            throw new IllegalArgumentException("已提交，请核对 qB");
        }
        StateStore.Claim claim = null;
        synchronized (AniUtil.class) {
            Ani owner = checkCollection(draft, hash, selected, torrent.getFilenames().length, store.owners(hash));
            if (owner != null) {
                long episode = store.episode(owner.getId(), owner.getSeason(), "COLLECTION", BigDecimal.ZERO);
                long candidate = store.candidate(episode, "collection", hash, hash, BigDecimal.ZERO, 0, "BOTH", List.of());
                claim = store.claimDownload(episode, candidate, hash, savePath, hash)
                        .orElseThrow(() -> new IllegalArgumentException("合集已提交或提交待确认"));
            }
            if (!store.reserveCollection(hash)) {
                if (claim != null) store.cancelReady(claim.id(), "COLLECTION_PENDING");
                throw new IllegalArgumentException("提交待确认，请先核对 qB");
            }
            if (claim != null && !store.intent(claim, System.currentTimeMillis())) {
                store.clearCollectionIntent(hash);
                throw new IllegalArgumentException("投递任务已失效");
            }
            boolean sent;
            try {
                sent = DownloadJournal.post(request);
            } catch (RuntimeException e) {
                if (claim != null) store.uncertain(claim, "QB_UNCONFIRMED");
                throw new IllegalArgumentException("提交待确认，请先核对 qB");
            }
            if (!sent) {
                if (claim != null) store.rejected(claim);
                store.clearCollectionIntent(hash);
                throw new IllegalArgumentException("qB 拒绝添加合集");
            }
        }
        try {
            for (int i = 0; i < 3; i++) {
                if (i > 0) ThreadUtil.sleep(500);
                if (!qBittorrent.present(host, hash)) continue;
                if (claim != null) store.accepted(claim, hash, System.currentTimeMillis());
                store.clearCollectionIntent(hash);
                return;
            }
        } catch (RuntimeException ignored) {
            // Preserve the intent even when the status lookup fails.
        }
        if (claim != null) store.uncertain(claim, "QB_UNCONFIRMED");
        throw new IllegalArgumentException("提交待确认，请先核对 qB");
    }

}
