package com.github.nekolr.peashooter.config;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Slf4j
@Configuration
public class RestClientConfig {

    private CloseableHttpClient defaultHttpClient;

    @Bean("defaultRestClient")
    public RestClient defaultRestClient() {
        final Timeout readTimeout = Timeout.ofSeconds(30);
        final Timeout connectTimeout = Timeout.ofSeconds(15);

        PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();

        // 配置连接参数
        ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setConnectTimeout(connectTimeout) // 15 秒连接超时
                .build();
        connectionManager.setDefaultConnectionConfig(connectionConfig);

        // 配置请求超时
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectionRequestTimeout(connectTimeout)
                .setResponseTimeout(readTimeout) // 响应超时
                .build();

        // 构建 HttpClient
        this.defaultHttpClient = HttpClientBuilder.create()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .build();

        // 创建并配置 HttpComponentsClientHttpRequestFactory
        HttpComponentsClientHttpRequestFactory factory = new HttpComponentsClientHttpRequestFactory(defaultHttpClient);
        factory.setReadTimeout(readTimeout.toDuration()); // 30 秒读取超时
        factory.setConnectionRequestTimeout(connectTimeout.toDuration()); // 15 秒连接超时

        return RestClient.builder()
                .requestFactory(factory)
                .build();
    }

    @PreDestroy
    public void destroy() {
        if (defaultHttpClient != null) {
            try {
                defaultHttpClient.close(CloseMode.GRACEFUL);
            } catch (Exception e) {
                log.warn("关闭默认 HttpClient 失败", e);
            }
        }
    }
}
