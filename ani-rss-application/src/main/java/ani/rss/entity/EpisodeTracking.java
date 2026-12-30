package ani.rss.entity;

import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.util.List;
import java.util.Set;

/** Server-owned, season-scoped state. History is never a file receipt. */
@Data
@Accessors(chain = true)
public class EpisodeTracking implements Serializable {
    private boolean firstFeed;
    private int season;
    private boolean ova;
    private String mapping;
    private String filters;
    private int start = 1;
    private int aired;
    private int observed;
    private int previousTotal;
    private Set<Integer> deferred = Set.of();
    private Set<Double> history = Set.of();
    private Set<Integer> approved = Set.of();
    private List<Item> candidates = List.of();
}
