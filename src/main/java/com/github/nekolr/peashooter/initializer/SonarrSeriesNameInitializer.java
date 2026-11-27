package com.github.nekolr.peashooter.initializer;

import com.github.nekolr.peashooter.config.SettingsManager;
import com.github.nekolr.peashooter.service.ISonarrService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Slf4j
@Component
@RequiredArgsConstructor
public class SonarrSeriesNameInitializer {

    private final ISonarrService sonarrService;
    private final SettingsManager settingsManager;

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        initSonarrSeriesName();
    }

    private void initSonarrSeriesName() {
        String apiKey = settingsManager.get().getTheMovieDb().getApiKey();
        if (!StringUtils.hasText(apiKey)) {
            log.warn("没有配置 TheMovieDb 的 ApiKey，初始化任务终止");
        } else {
            try {
                sonarrService.refreshSeriesNameList();
            } catch (Exception e) {
                log.warn("启动时同步 Sonarr 剧集名称失败，可稍后在页面手动刷新: {}", e.getMessage());
            }
        }
    }
}
