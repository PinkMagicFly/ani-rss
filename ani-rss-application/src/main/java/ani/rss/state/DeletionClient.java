package ani.rss.state;

import ani.rss.download.QbSnapshot;
import ani.rss.download.qBittorrent;
import ani.rss.entity.Config;
import ani.rss.service.DownloadService;
import ani.rss.util.basic.HttpReq;

import java.util.*;

interface DeletionClient {
    record Task(String hash, long added, String directory, String temporary, Map<String,Long> files) {}

    Map<String,Task> inventory();
    void remove(String hash);

    static DeletionClient live(Config config) {
        return new DeletionClient() {
            @Override public Map<String,Task> inventory() {
                if (!new qBittorrent(new DownloadService()).login(false, config))
                    throw new IllegalStateException("qB 登录失败");
                Map<String,Task> result = new TreeMap<>();
                for (var t : QbSnapshot.read(config).torrents().values()) {
                    Map<String,Long> files = new TreeMap<>();
                    for (var f : qBittorrent.files(t.info(), false, config)) {
                        if (f.getSize() == null || f.getSize() < 0 || f.getName().isBlank()
                                || files.put(f.getName(), f.getSize()) != null)
                            throw new IllegalStateException("qB 文件清单无效");
                    }
                    if (files.isEmpty()) throw new IllegalStateException("qB 文件清单不完整");
                    result.put(t.hash(), new Task(t.hash(), t.added(), t.directory().toString(), t.temporary(), files));
                }
                return result;
            }

            @Override public void remove(String hash) {
                HttpReq.post(config.getDownloadToolHost() + "/api/v2/torrents/delete")
                        .form("hashes", hash).form("deleteFiles", false)
                        .setFollowRedirects(false).thenFunction(r -> {
                            if (r.getStatus() != 200) throw new IllegalStateException("qB 移除未确认");
                            return true;
                        });
            }
        };
    }
}
