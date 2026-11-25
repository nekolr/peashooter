package com.github.nekolr.peashooter.rss.loader;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.github.nekolr.peashooter.config.ProxyRestClientProvider;
import com.github.nekolr.peashooter.util.FeedUtils;
import com.rometools.rome.feed.synd.SyndEntry;
import com.rometools.rome.feed.synd.SyndFeed;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class RssLoaderImpl implements RssLoader {

    private final RestClient defaultRestClient;
    private final ProxyRestClientProvider proxyRestClientProvider;

    @Override
    public String loadFromFile(String filepath) {
        try {
            return Files.readString(Paths.get(filepath), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("Error reading file: {}", filepath, e);
            throw new RuntimeException(e);
        }
    }

    @Override
    public List<SyndEntry> loadEntriesFromFile(String filepath) {
        if (!Files.exists(Paths.get(filepath))) {
            return Collections.emptyList();
        }
        try {
            String xml = this.loadFromFile(filepath);
            if (!StringUtils.hasText(xml)) {
                return Collections.emptyList();
            }
            SyndFeed feed = FeedUtils.getFeed(xml);
            return FeedUtils.getEntries(feed);
        } catch (Exception e) {
            log.warn("加载或解析 RSS 文件失败：{}", filepath, e);
            return Collections.emptyList();
        }
    }

    @Override
    public String load(String url, boolean useProxy) {
        RestClient restClient = useProxy ? proxyRestClientProvider.get() : defaultRestClient;
        try {
            ResponseEntity<String> response = restClient.get()
                    .uri(url)
                    .retrieve()
                    .toEntity(String.class);

            if (response.getStatusCode() != HttpStatus.OK) {
                return null;
            }

            return response.getBody();
        } catch (Exception e) {
            log.error("Error loading file: {}, {}", url, e.getMessage());
            return null;
        }

    }
}
