package ani.rss.task;

import ani.rss.state.DeletionGate;

import ani.rss.entity.Ani;
import ani.rss.entity.BgmInfo;
import ani.rss.entity.Config;
import ani.rss.service.AniService;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.BgmUtil;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.StrUtil;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 用于更新BGM评分
 */
@Slf4j
@Component
public class BgmTask implements BaseTask {

    @Resource
    private AniService aniService;

    @Override
    public void accept(AtomicBoolean loop) {
        refresh(loop);
        ThreadUtil.sleep(12, TimeUnit.HOURS);
    }

    void refresh(AtomicBoolean loop) {
        List<Ani> aniList = AniUtil.ANI_LIST;
        for (Ani ani : aniList) {
            if (!loop.get()) {
                return;
            }
            Boolean enable = ani.getEnable();
            if (!enable || (StrUtil.isBlank(ani.getBgmUrl()) && (StrUtil.isNotBlank(ani.getTmdbUrl()) || !"mikan".equals(ani.getType())))) {
                continue;
            }
            try (var lease = DeletionGate.enter(ani.getId())) {
                if (lease == null || !AniUtil.ANI_LIST.contains(ani)) continue;
                BgmInfo info = BgmUtil.getBgmInfo(ani);
                Double score = BgmUtil.score(info);
                if (score != null) ani.setScore(score);
                Config config = ConfigUtil.CONFIG;
                if (Boolean.TRUE.equals(config.getUpdateTotalEpisodeNumber())) {
                    aniService.updateTotalEpisodeNumber(ani, info, config.getForceUpdateTotalEpisodeNumber());
                }
            } catch (RuntimeException failure) {
                log.warn("{} Bangumi 资料更新失败，保留原值，请手动核对", ani.getTitle());
            }
        }
        AniUtil.sync();
    }
}
