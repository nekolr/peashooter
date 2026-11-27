package com.github.nekolr.peashooter.service.impl;

import com.github.nekolr.peashooter.api.qb.QBittorrentApi;
import com.github.nekolr.peashooter.api.sonarr.SonarrV3Api;
import com.github.nekolr.peashooter.api.sonarr.response.Status;
import com.github.nekolr.peashooter.config.Settings;
import com.github.nekolr.peashooter.config.Settings.*;
import com.github.nekolr.peashooter.config.SettingsManager;
import com.github.nekolr.peashooter.controller.cmd.settings.*;
import com.github.nekolr.peashooter.service.ISettingsService;
import com.github.nekolr.peashooter.util.RandomUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Objects;

@Slf4j
@Service
@RequiredArgsConstructor
public class SettingsServiceImpl implements ISettingsService {

    private final SonarrV3Api sonarrV3Api;
    private final QBittorrentApi qBittorrentApi;
    private final SettingsManager settingsManager;

    @Override
    public boolean testSonarr() {
        try {
            Status status = sonarrV3Api.getStatus();
            return Objects.nonNull(status);
        } catch (Exception e) {
            log.warn("测试 Sonarr 连接失败: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public boolean testQb() {
        try {
            return qBittorrentApi.getAppVersion().isPresent();
        } catch (Exception e) {
            log.warn("测试 qBittorrent 连接失败: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public void setBasic(SetBasicCmd cmd) {
        Basic basic = Settings.Basic.builder()
                .mappingUrl(cmd.mappingUrl())
                .apiKey(cmd.apiKey())
                .build();

        // 在锁内构造全新的 Settings 整体替换，避免并发更新丢失与可见性问题
        settingsManager.update(settings -> new Settings(basic, settings.getSonarr(), settings.getQbittorrent(),
                settings.getHttpProxy(), settings.getTheMovieDb()));
    }

    @Override
    public void setProxy(SetHttpProxyCmd cmd) {
        HttpProxy httpProxy = Settings.HttpProxy.builder()
                .ip(cmd.ip())
                .port(cmd.port())
                .build();

        settingsManager.update(settings -> new Settings(settings.getBasic(), settings.getSonarr(), settings.getQbittorrent(),
                httpProxy, settings.getTheMovieDb()));
    }

    @Override
    public void setSonarr(SetSonarrCmd cmd) {
        Sonarr sonarr = Settings.Sonarr.builder()
                .url(cmd.url())
                .apiKey(cmd.apiKey())
                .syncSeconds(cmd.syncSeconds())
                .build();

        settingsManager.update(settings -> new Settings(settings.getBasic(), sonarr, settings.getQbittorrent(),
                settings.getHttpProxy(), settings.getTheMovieDb()));
    }

    @Override
    public void setQbittorrent(SetQbittorrentCmd cmd) {
        QBitTorrent qBitTorrent = Settings.QBitTorrent.builder()
                .url(cmd.url())
                .username(cmd.username())
                .password(cmd.password())
                .build();

        settingsManager.update(settings -> new Settings(settings.getBasic(), settings.getSonarr(), qBitTorrent,
                settings.getHttpProxy(), settings.getTheMovieDb()));
    }

    @Override
    public String refreshApiKey() {
        Settings updated = settingsManager.update(settings -> {
            String apiKey = RandomUtil.generate(32);
            Basic basic = new Basic(apiKey, settings.getBasic().getMappingUrl());
            return new Settings(basic, settings.getSonarr(), settings.getQbittorrent(),
                    settings.getHttpProxy(), settings.getTheMovieDb());
        });
        return updated.getBasic().getApiKey();
    }

    @Override
    public Settings get() {
        return settingsManager.get();
    }

    @Override
    public void setTheMovieDb(SetTheMovieDbCmd cmd) {
        TheMovieDb theMovieDb = Settings.TheMovieDb.builder()
                .apiKey(cmd.apiKey())
                .useProxy(cmd.useProxy())
                .build();

        settingsManager.update(settings -> new Settings(settings.getBasic(), settings.getSonarr(), settings.getQbittorrent(),
                settings.getHttpProxy(), theMovieDb));
    }
}
