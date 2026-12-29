package ani.rss.entity;

import java.io.Serializable;
import java.util.List;

/** Aliases keep a provisional source entry or link until its hash is known. */
public record TorrentBan(String infoHash, List<String> aliases) implements Serializable {}
