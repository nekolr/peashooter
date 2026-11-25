package com.github.nekolr.peashooter.config;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.util.Objects;

/**
 * 代理 RestClient 的按需提供者：
 * 每次获取时比对当前代理配置（ip:port），变更时优雅关闭旧的 HttpClient 与连接池并重建 RestClient，
 * 使代理配置修改后无需重启应用即可生效且不泄漏连接资源。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProxyRestClientProvider {

    private final SettingsManager settingsManager;

    private volatile RestClient current;

    private CloseableHttpClient currentHttpClient;

    private volatile String lastProxyAddress = "";

    /**
     * 获取当前生效的代理 RestClient，代理配置变更时自动重建
     */
    public RestClient get() {
        Settings.HttpProxy proxy = currentHttpProxy();
        String address = formatProxyAddress(proxy);
        if (current == null || !Objects.equals(address, lastProxyAddress)) {
            synchronized (this) {
                proxy = currentHttpProxy();
                address = formatProxyAddress(proxy);
                if (current == null || !Objects.equals(address, lastProxyAddress)) {
                    CloseableHttpClient oldHttpClient = currentHttpClient;
                    ClientBundle bundle = build(proxy);
                    current = bundle.restClient();
                    currentHttpClient = bundle.httpClient();
                    lastProxyAddress = address;
                    if (oldHttpClient != null) {
                        closeQuietly(oldHttpClient);
                        log.info("代理配置变更，已关闭旧连接池并重建代理 RestClient，当前代理: {}", address);
                    }
                }
            }
        }
        return current;
    }

    @PreDestroy
    public synchronized void destroy() {
        if (currentHttpClient != null) {
            closeQuietly(currentHttpClient);
            currentHttpClient = null;
        }
        current = null;
    }

    private Settings.HttpProxy currentHttpProxy() {
        Settings settings = settingsManager.get();
        return settings != null ? settings.getHttpProxy() : null;
    }

    private String formatProxyAddress(Settings.HttpProxy proxy) {
        if (proxy == null || !StringUtils.hasText(proxy.getIp()) || proxy.getPort() == null || proxy.getPort() <= 0) {
            return "";
        }
        return proxy.getIp() + ":" + proxy.getPort();
    }

    private ClientBundle build(Settings.HttpProxy proxy) {
        final Timeout readTimeout = Timeout.ofSeconds(30);
        final Timeout connectTimeout = Timeout.ofSeconds(15);

        PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();

        // 配置连接参数
        ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setConnectTimeout(connectTimeout) // 15 秒连接超时
                .build();
        connectionManager.setDefaultConnectionConfig(connectionConfig);

        // 构建 HttpClient
        HttpClientBuilder httpClientBuilder = HttpClientBuilder.create()
                .setConnectionManager(connectionManager);

        // 设置代理（基于本次持锁快照，避免空指针与并发读不一致）
        if (proxy != null && StringUtils.hasText(proxy.getIp()) && proxy.getPort() != null && proxy.getPort() > 0) {
            HttpHost httpHost = new HttpHost("http", proxy.getIp(), proxy.getPort());
            httpClientBuilder.setProxy(httpHost);
            log.info("Created RestClient with HTTP proxy: {}:{}", proxy.getIp(), proxy.getPort());
        }

        // 配置请求超时
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectionRequestTimeout(connectTimeout)
                .setResponseTimeout(readTimeout) // 响应超时
                .build();
        httpClientBuilder.setDefaultRequestConfig(requestConfig);

        CloseableHttpClient httpClient = httpClientBuilder.build();

        // 创建并配置 HttpComponentsClientHttpRequestFactory
        HttpComponentsClientHttpRequestFactory factory = new HttpComponentsClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout.toDuration()); // 30 秒读取超时
        factory.setConnectionRequestTimeout(connectTimeout.toDuration()); // 15 秒连接超时

        RestClient restClient = RestClient.builder()
                .requestFactory(factory)
                .build();
        return new ClientBundle(restClient, httpClient);
    }

    private void closeQuietly(CloseableHttpClient httpClient) {
        try {
            httpClient.close(CloseMode.GRACEFUL);
        } catch (Exception e) {
            log.warn("关闭旧代理 HttpClient 失败", e);
        }
    }

    private record ClientBundle(RestClient restClient, CloseableHttpClient httpClient) {
    }
}
