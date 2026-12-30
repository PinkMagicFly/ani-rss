package ani.rss.config;

import ani.rss.commons.MavenUtils;
import ani.rss.service.TaskService;
import ani.rss.state.LocalFiles;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.net.NetUtil;
import cn.hutool.core.util.RuntimeUtil;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;

@Slf4j
@Component
public class Runner implements ApplicationRunner {

    @Resource
    private TaskService taskService;

    @Value("${server.port}")
    private String port;

    void initialize() throws Exception {
        RecoveryMode.setCurrent(RecoveryMode.BOOTING);
        RecoveryMode mode = RecoveryMode.read(ConfigUtil.getConfigDir().toPath());
        LocalFiles.live().startup();
        ConfigUtil.load();
        ani.rss.state.SubscriptionDeletion.live().recover(mode == RecoveryMode.NORMAL);
        if (mode == RecoveryMode.NORMAL) ConfigUtil.backup();
        taskService.start(mode);
        RecoveryMode.setCurrent(mode);
        log.info("运行模式 {}", mode);
    }

    @Override
    public void run(@NonNull ApplicationArguments args) {
        try {
            initialize();
            String build = MavenUtils.getBuildInfo();
            log.info("ANI-RSS {}", build.isEmpty() ? MavenUtils.getVersion() : build.replace('\n', ' '));

            for (String ip : NetUtil.localIpv4s()) {
                InetSocketAddress inetSocketAddress = new InetSocketAddress(ip, Integer.parseInt(port));
                if (NetUtil.isOpen(inetSocketAddress, 100)) {
                    log.info("http://{}:{}", ip, port);
                }
            }
        } catch (Exception e) {
            String reason = e instanceof java.sql.SQLException || e instanceof java.io.IOException
                    || e instanceof IllegalArgumentException ? e.getMessage() : e.getClass().getSimpleName();
            log.error("启动失败，未启动调度 {}", reason);
            System.exit(1);
        }
        RuntimeUtil.addShutdownHook(() -> log.info("程序退出..."));
    }
}
