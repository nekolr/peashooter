package com.github.nekolr.peashooter.api.qb.client;

import com.github.nekolr.peashooter.api.qb.QBittorrentApi;
import com.github.nekolr.peashooter.api.qb.response.AppVersion;
import com.github.nekolr.peashooter.api.qb.response.SID;
import com.github.nekolr.peashooter.config.Settings;
import com.github.nekolr.peashooter.config.SettingsManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.nekolr.peashooter.constant.Peashooter.normalizeBaseUrl;

@Slf4j
@Component
@RequiredArgsConstructor
public class QBittorrentClient implements QBittorrentApi {

    private final SettingsManager settingsManager;
    private final RestClient defaultRestClient;
    private static final String COOKIE_VALUE_PREFIX = "SID=";
    private static final String RENAME_TORRENT_URI_PARAM_HASH = "hash";
    private static final String RENAME_TORRENT_URI_PARAM_NAME = "name";
    private static final String LOGIN_URI_FORM_PARAM_USERNAME = "username";
    private static final String LOGIN_URI_FORM_PARAM_PASSWORD = "password";

    /**
     * 缓存登录态及对应的配置指纹，当 qBittorrent 地址或账号密码变更时自动失效
     */
    private final AtomicReference<CachedSid> sidCache = new AtomicReference<>();

    @Override
    public Optional<SID> login() {
        Settings.QBitTorrent qb = settingsManager.get().getQbittorrent();
        if (Objects.isNull(qb) || !StringUtils.hasText(qb.getUrl())) {
            return Optional.empty();
        }
        String baseUrl = normalizeBaseUrl(qb.getUrl());
        String configKey = baseUrl + "\0" + qb.getUsername() + "\0" + qb.getPassword();

        CachedSid cached = sidCache.get();
        if (cached != null && Objects.equals(cached.configKey(), configKey)) {
            return Optional.of(cached.sid());
        }

        MultiValueMap<String, String> formData = new LinkedMultiValueMap<>();
        formData.add(LOGIN_URI_FORM_PARAM_USERNAME, qb.getUsername());
        formData.add(LOGIN_URI_FORM_PARAM_PASSWORD, qb.getPassword());

        ResponseEntity<String> response = defaultRestClient.post()
                .uri(baseUrl + LOGIN_URI)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(formData)
                .retrieve()
                .onStatus(HttpStatusCode::isError, (req, resp) -> {
                })
                .toEntity(String.class);

        if (response.getStatusCode() != HttpStatus.OK) {
            log.warn("登录 qBittorrent 失败，status: {}, body: {}", response.getStatusCode(), response.getBody());
            return Optional.empty();
        }

        List<String> setCookieHeaders = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        if (setCookieHeaders != null) {
            for (String setCookieHeader : setCookieHeaders) {
                if (setCookieHeader != null && setCookieHeader.startsWith(COOKIE_VALUE_PREFIX)) {
                    String sidValue = setCookieHeader.split(";")[0].substring(COOKIE_VALUE_PREFIX.length());
                    SID sid = new SID(sidValue);
                    sidCache.set(new CachedSid(configKey, sid));
                    return Optional.of(sid);
                }
            }
        }
        log.warn("登录 qBittorrent 未返回 SID Cookie，响应体: {}", response.getBody());
        return Optional.empty();
    }

    @Override
    @Retryable(multiplier = 1.5)
    public Optional<AppVersion> getAppVersion() {
        try {
            Settings.QBitTorrent qb = settingsManager.get().getQbittorrent();
            if (Objects.isNull(qb) || !StringUtils.hasText(qb.getUrl())) {
                return Optional.empty();
            }
            Optional<SID> sidOp = this.login();
            if (sidOp.isEmpty()) {
                return Optional.empty();
            }
            String url = normalizeBaseUrl(qb.getUrl()) + APP_VERSION_URI;
            String cookieValue = COOKIE_VALUE_PREFIX + sidOp.get().sid();

            ResponseEntity<String> response = defaultRestClient.get()
                    .uri(url)
                    .header(HttpHeaders.COOKIE, cookieValue)
                    .retrieve()
                    .toEntity(String.class);

            if (response.getStatusCode() != HttpStatus.OK) {
                return Optional.empty();
            }

            return Optional.of(new AppVersion(response.getBody()));
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.FORBIDDEN) {
                sidCache.set(null);
            }
            throw e;
        }
    }

    @Override
    @Retryable(multiplier = 1.5)
    public boolean renameTorrent(String hash, String name) {
        try {
            Settings.QBitTorrent qb = settingsManager.get().getQbittorrent();
            if (Objects.isNull(qb) || !StringUtils.hasText(qb.getUrl())) {
                return false;
            }
            Optional<SID> sidOp = this.login();
            if (sidOp.isEmpty()) {
                return false;
            }
            String url = normalizeBaseUrl(qb.getUrl()) + RENAME_TORRENT_URI;
            String cookieValue = COOKIE_VALUE_PREFIX + sidOp.get().sid();

            MultiValueMap<String, String> formData = new LinkedMultiValueMap<>();
            formData.add(RENAME_TORRENT_URI_PARAM_HASH, hash);
            formData.add(RENAME_TORRENT_URI_PARAM_NAME, name);

            ResponseEntity<Void> response = defaultRestClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .header(HttpHeaders.COOKIE, cookieValue)
                    .body(formData)
                    .retrieve()
                    .toBodilessEntity();

            return response.getStatusCode() == HttpStatus.OK;
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.FORBIDDEN) {
                sidCache.set(null);
            }
            throw e;
        }
    }

    private record CachedSid(String configKey, SID sid) {
    }
}
