package ani.rss.util.other;

import ani.rss.service.DownloadCompletion;
import ani.rss.state.DeliveryJournal;
import ani.rss.state.SubscriptionRules;
import ani.rss.state.DownloadJournal;
import ani.rss.state.TorrentIdentity;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.Item;
import ani.rss.entity.StandbyRss;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.enums.StringEnum;
import ani.rss.util.basic.HttpReq;
import cn.hutool.core.date.DatePattern;
import cn.hutool.core.date.DateTime;
import cn.hutool.core.date.DateUnit;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.util.*;
import lombok.extern.slf4j.Slf4j;
import org.w3c.dom.*;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.io.StringReader;
import java.util.*;
import java.sql.SQLException;
import java.util.function.Function;


@Slf4j
public class ItemsUtil {

    public record Feed(List<Item> items, int rawCount) {
        public String status() {
            return !items.isEmpty() ? "SUCCESS" : rawCount == 0 ? "EMPTY" : "FILTERED";
        }
    }

    public static final class FeedFailure extends IllegalStateException {
        private FeedFailure(String reason) {
            super(reason);
        }
    }

    public static List<Item> getItems(Ani ani) {
        return getItems(ani, false).items();
    }

    public static Feed getItems(Ani ani, boolean preview) {
        return fetch(ani, ani.getUrl(), ani.getSubgroup(), true, preview);
    }

    public static List<Item> getStandbyItems(Ani ani, StandbyRss rss) {
        return getStandbyItems(ani, rss, false).items();
    }

    public static Feed getStandbyItems(Ani ani, StandbyRss rss, boolean preview) {
        Ani clone = ObjUtil.clone(ani);
        clone.setOffset(rss.getOffset()).setSourceId(rss.getSourceId());
        if (rss.getRssDownloadRuleName() != null) {
            clone.setRssDownloadRuleName(rss.getRssDownloadRuleName());
        }
        return fetch(clone, rss.getUrl(), rss.getLabel(), false, preview);
    }

    private static Feed fetch(Ani ani, String url, String label, boolean master, boolean preview) {
        String xml;
        try {
            xml = HttpReq.get(url)
                    .timeout(ConfigUtil.CONFIG.getRssTimeout() * 1000)
                    .thenFunction(res -> {
                        if (!res.isOk()) throw new FeedFailure("HTTP " + res.getStatus());
                        return res.body();
                    });
        } catch (FeedFailure e) {
            throw e;
        } catch (RuntimeException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause())
                if (cause instanceof java.net.SocketTimeoutException) throw new FeedFailure("TIMEOUT");
            throw new FeedFailure("NETWORK");
        }
        Item prototype = new Item().setSubgroup(StrUtil.blankToDefault(label, "未知字幕组")).setMaster(master);
        try {
            Feed feed = parse(ani, xml, prototype, preview);
            feed.items().sort(Comparator.comparingDouble(Item::getEpisode));
            return feed;
        } catch (RuntimeException e) {
            throw new FeedFailure("PARSE");
        }
    }

    private static Element channel(String xml) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var parser = factory.newDocumentBuilder();
            // Suppress SAX's default stderr output, which can quote the response.
            parser.setErrorHandler(new DefaultHandler());
            Element root = parser.parse(new InputSource(new StringReader(xml.replaceFirst("^\\uFEFF", "").stripLeading()))).getDocumentElement();
            if ("rss".equals(root.getNodeName())) {
                Element channel = XmlUtil.getElement(root, "channel");
                if (channel != null && channel.getParentNode() == root) return channel;
            }
        } catch (Exception ignored) {
            // Do not expose the XML or subscription URL to callers.
        }
        throw new FeedFailure("PARSE");
    }

    public static List<Item> getItems(Ani ani, String xml, Item newItem) {
        return parse(ani, xml, newItem, false).items();
    }

    private static Feed parse(Ani ani, String xml, Item newItem, boolean preview) {
        int rawCount = 0;
        List<String> exclude = ani.getExclude();
        List<String> match = ani.getMatch();

        List<Item> items = new ArrayList<>();

        NodeList childNodes = channel(xml).getChildNodes();
        Config config = ConfigUtil.CONFIG;
        List<String> globalExcludeList = config.getExclude();
        Boolean globalExclude = ani.getGlobalExclude();

        for (int i = childNodes.getLength() - 1; i >= 0; i--) {
            Node item = childNodes.item(i);
            String nodeName = item.getNodeName();
            if (!nodeName.equals("item")) {
                continue;
            }
            rawCount++;
            String itemTitle = "";
            String torrent = "";
            String length = "";
            String infoHash = "";
            String guid = "";

            String size = "0MB";

            DateTime pubDate = null;

            NodeList itemChildNodes = item.getChildNodes();
            for (int j = 0; j < itemChildNodes.getLength(); j++) {
                Node itemChild = itemChildNodes.item(j);
                String itemChildNodeName = itemChild.getNodeName();
                if (itemChildNodeName.equals("title")) {
                    itemTitle = itemChild.getTextContent();
                }

                if (itemChildNodeName.equals("enclosure")) {
                    NamedNodeMap attributes = itemChild.getAttributes();
                    torrent = attributes.getNamedItem("url").getNodeValue();
                    length = Optional.of(attributes)
                            .map(it -> it.getNamedItem("length"))
                            .map(Node::getNodeValue)
                            .filter(NumberUtil::isLong)
                            .orElse("1");
                }
                if ("guid".equals(itemChildNodeName)) guid = itemChild.getTextContent().trim();

                if ("nyaa:infoHash".equals(itemChildNodeName)) {
                    infoHash = itemChild.getTextContent();
                }
                if (itemChildNodeName.equals("nyaa:size")) {
                    size = itemChild.getTextContent();
                }

                if (itemChildNodeName.equals("pubDate")) {
                    try {
                        pubDate = DateUtil.parse(itemChild.getTextContent(), DatePattern.HTTP_DATETIME_PATTERN);
                    } catch (Exception ignored) {
                    }
                }

                if (itemChildNodeName.equals("torrent")) {
                    try {
                        Element infoHashEl = XmlUtil.getElement((Element) itemChild, "infohash");
                        if (Objects.nonNull(infoHashEl)) {
                            infoHash = infoHashEl.getTextContent();
                        }

                        Element pubDateEl = XmlUtil.getElement((Element) itemChild, "pubDate");
                        if (Objects.nonNull(pubDateEl)) {
                            String pubDateStr = pubDateEl.getTextContent();
                            pubDateStr = pubDateStr.replaceAll("\\.\\d+$", "");
                            pubDate = DateUtil.parse(pubDateStr, DatePattern.UTC_SIMPLE_PATTERN);
                        }
                    } catch (Exception ignored) {
                    }
                }

                if (itemChildNodeName.equals("link")) {
                    String link = itemChild.getTextContent();
                    if (!link.toLowerCase(Locale.ROOT).matches(".*[.]torrent([?#].*)?|magnet:.*")) {
                        continue;
                    }
                    torrent = link;
                }

            }

            if (StrUtil.isBlank(torrent)) {
                continue;
            }

            String hash = TorrentIdentity.hash(torrent);
            if (hash == null) hash = TorrentIdentity.hash(infoHash);
            if (hash == null) hash = TorrentIdentity.hash(guid);
            String entry = !guid.isBlank() && TorrentIdentity.hash(guid) == null ? guid : torrent;
            String entryId = hash == null || !entry.equals(torrent)
                    ? "entry:" + SubscriptionRules.stable(ani.getSourceId(), entry) : null;

            try {
                if (StrUtil.isNotBlank(length) && size.equals("0MB")) {
                    Double l = Long.parseLong(length) / 1024.0 / 1024;
                    size = NumberUtil.decimalFormat("0.00", l) + "MB";
                }
            } catch (Exception e) {
                log.warn(e.getMessage());
            }

            Item addNewItem = ObjectUtil.clone(newItem);
            String resolvedSubgroup = RssDownloadRuleUtil.resolveSubgroup(ani, itemTitle, newItem.getSubgroup());

            addNewItem
                    .setEpisode(1.0)
                    .setTitle(itemTitle)
                    .setReName(itemTitle)
                    .setTorrent(torrent)
                    .setInfoHash(hash)
                    .setEntryId(entryId)
                    .setSize(size)
                    .setSubgroup(resolvedSubgroup)
                    .setPubDate(pubDate);

            Function<String, String> map = s -> {
                String subgroup = ReUtil.get(StringEnum.SUBGROUP_REG_STR, s, 1);
                if (StrUtil.isBlank(subgroup)) {
                    return s;
                }
                if (subgroup.equals(newItem.getSubgroup())) {
                    return ReUtil.get(StringEnum.SUBGROUP_REG_STR, s, 2);
                }
                return "";
            };

            // 排除
            if (!exclude.isEmpty()) {
                if (exclude.stream().map(map).filter(StrUtil::isNotBlank).anyMatch(s -> ReUtil.contains(s, addNewItem.getTitle()))) {
                    continue;
                }
            }

            // 匹配
            if (!match.isEmpty()) {
                if (match.stream().map(map).filter(StrUtil::isNotBlank).anyMatch(s -> !ReUtil.contains(s, addNewItem.getTitle()))) {
                    continue;
                }
            }

            // 全局排除
            if (globalExclude) {
                if (globalExcludeList.stream().map(map).filter(StrUtil::isNotBlank).anyMatch(s -> ReUtil.contains(s, addNewItem.getTitle()))) {
                    continue;
                }
            }

            if (!RssDownloadRuleUtil.hit(ani, addNewItem.getTitle())) {
                continue;
            }

            items.add(addNewItem);
        }

        items = items.stream()
                .filter(item -> {
                    try {
                        return RenameUtil.rename(ani, item, preview);
                    } catch (Exception e) {
                        log.warn("RSS 集次解析失败 {}", e.getClass().getSimpleName());
                    }
                    return false;
                }).toList();
        // Keep alternatives until the scheduler has applied the latest bans.
        return new Feed(new ArrayList<>(items), rawCount);
    }

    public static List<Item> preferMandarinItems(List<Item> items) {
        return items.stream().sorted(Comparator.comparingDouble(Item::getEpisode)
                .thenComparing(item -> !isMandarinRelated(item.getTitle()))).toList();
    }

    private static boolean isMandarinRelated(String title) {
        if (StrUtil.isBlank(title)) {
            return false;
        }
        return ReUtil.contains("国语|國語|国配|國配|普通话|普通話|中配|华语|華語|Mandarin|mandarin|中文配音", title);
    }

    private static boolean checkOmissions(Ani ani) {
        return Boolean.TRUE.equals(ConfigUtil.CONFIG.getOmit()) && Boolean.TRUE.equals(ani.getOmit())
                && !Boolean.TRUE.equals(ani.getOva());
    }

    public static List<Integer> omitList(Ani ani) {
        return checkOmissions(ani) ? missing(episodeMarkerNumbers(ani)) : new ArrayList<>();
    }

    public static List<Integer> omitList(Ani ani, Set<String> cache) {
        return checkOmissions(ani) ? missing(markerNumbers(ani.getSeason(), cache)) : List.of();
    }

    private static List<Integer> missing(TreeSet<Integer> episodes) {
        ArrayList<Integer> list = new ArrayList<>();
        if (episodes.isEmpty()) {
            return list;
        }

        int max = episodes.last();
        int min = episodes.first();
        if (max == min) {
            return list;
        }

        for (int ep = min; ep <= max; ep++) {
            if (episodes.contains(ep)) {
                // 包含该集
                continue;
            }
            if (50 < list.size()) {
                // 防止list过多
                return list;
            }
            list.add(ep);
        }
        return list;
    }

    public static TreeSet<Integer> episodeMarkerNumbers(Ani ani) {
        File dir = TorrentUtil.torrentDirectory(ConfigUtil.getConfigDir(), ani);
        File[] files = dir.listFiles(file -> file.isFile() && StrUtil.endWithIgnoreCase(file.getName(), ".episode"));
        if (files == null) return new TreeSet<>();
        return markerNumbers(ani.getSeason(), Arrays.stream(files).map(File::getName).toList());
    }

    private static TreeSet<Integer> markerNumbers(int season, Collection<String> files) {
        TreeSet<Integer> episodes = new TreeSet<>();
        for (String name : files) {
            if (!StrUtil.endWithIgnoreCase(name, ".episode")) continue;
            String seasonStr = ReUtil.get(StringEnum.SEASON_REG, name, 1);
            String episodeStr = ReUtil.get(StringEnum.SEASON_REG, name, 2);
            if (seasonStr == null || episodeStr == null || season != Double.parseDouble(seasonStr)) continue;
            double number = Double.parseDouble(episodeStr);
            if (number == Math.rint(number) && number < Integer.MAX_VALUE) episodes.add((int) number);
        }
        return episodes;
    }

    public static synchronized boolean episodeMarkersCompleted(Ani ani) {
        Integer totalEpisodeNumber = ani.getTotalEpisodeNumber();
        if (Objects.isNull(totalEpisodeNumber) || totalEpisodeNumber < 1) {
            return false;
        }

        TreeSet<Integer> episodes = episodeMarkerNumbers(ani);
        return episodes.size() == totalEpisodeNumber;
    }

    /**
     * 检测是否缺集
     *
     * @param ani
     */
    public static synchronized void omit(Ani ani, List<Item> checked) {
        List<Integer> list = omitList(ani);

        if (list.isEmpty()) {
            return;
        }

        // 缺少集数大于10个时可能是误判。因此不进行通知
        if (list.size() > 10) {
            return;
        }

        Integer season = ani.getSeason();
        String title = ani.getTitle();
        Map<Integer, String> missing = new LinkedHashMap<>();

        for (Integer ep : list) {
            var candidates = checked.stream().filter(item -> SubscriptionRules.logical(item) == ep).toList();
            if (ani.getEpisodeBans().contains(ep.doubleValue()) || ani.getNotDownload().contains(ep.doubleValue())
                    || !candidates.isEmpty() && candidates.stream().noneMatch(item ->
                    DownloadJournal.reason(ani, item) == DownloadJournal.Reason.ALLOW)) continue;
            String s = StrFormatter.format("缺少集数 {} S{}E{}", title, String.format("%02d", season), String.format("%02d", ep));
            missing.put(ep, s);
        }
        remind(ani, NotificationStatusEnum.OMIT, missing);
    }

    private static void remind(Ani ani, NotificationStatusEnum event, Map<Integer, String> lines) {
        if (lines.isEmpty() || DownloadCompletion.selected(ani, event) == null) return;
        try {
            new DeliveryJournal(DownloadJournal.store()).remind(ani.getId(), ani.getSeason(), event,
                    ani.getSubgroup(), lines, System.currentTimeMillis());
        } catch (SQLException e) {
            log.warn("{} 提醒登记失败", event);
        }
    }

    public static int currentEpisodeNumber(Ani ani) {
        TreeSet<Integer> episodes = episodeMarkerNumbers(ani);
        if (episodes.isEmpty()) {
            return 0;
        }
        return episodes.last();
    }

    /**
     * 摸鱼检测
     *
     * @param ani
     * @param items
     */
    public static void procrastinating(Ani ani, List<Item> items) {
        Config config = ConfigUtil.CONFIG;
        Boolean procrastinating = config.getProcrastinating();
        Integer procrastinatingDay = config.getProcrastinatingDay();
        if (!procrastinating) {
            return;
        }

        procrastinating = ani.getProcrastinating();

        if (!procrastinating) {
            // 未开启摸鱼检测
            return;
        }

        Boolean procrastinatingMasterOnly = config.getProcrastinatingMasterOnly();
        if (procrastinatingMasterOnly) {
            // 仅启用主rss摸鱼检测
            items = items.stream()
                    .filter(Item::getMaster)
                    .toList();
        }

        items.stream()
                .map(Item::getPubDate)
                .filter(Objects::nonNull)
                .mapToLong(Date::getTime)
                .max()
                .ifPresent(t -> {
                    DateTime date = DateUtil.date(t);
                    DateTime now = DateTime.now();

                    // 时间不对
                    if (now.getTime() <= t) {
                        return;
                    }
                    long day = DateUtil.between(date, now, DateUnit.DAY);
                    if (procrastinatingDay > day) {
                        // 未达到指定摸鱼时间
                        return;
                    }

                    String text = StrFormatter.format("检测到{}, 已摸鱼{}天", ani.getTitle(), day);
                    remind(ani, NotificationStatusEnum.PROCRASTINATING, Map.of(0, text));
                });
    }

    /**
     * 判断是否为 x.5 集
     *
     * @param item 集数
     * @return 判断结果
     */
    public static Boolean is5(Item item) {
        if (Objects.isNull(item)) {
            return false;
        }
        return is5(item.getEpisode());
    }

    /**
     * 判断是否为 x.5 集
     *
     * @param episode 集数
     * @return 判断结果
     */
    public static Boolean is5(Double episode) {
        if (Objects.isNull(episode)) {
            return false;
        }
        return episode.intValue() != episode;
    }

}
