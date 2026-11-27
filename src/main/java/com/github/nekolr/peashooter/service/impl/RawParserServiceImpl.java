package com.github.nekolr.peashooter.service.impl;

import com.github.nekolr.peashooter.api.sonarr.SonarrV3Api;
import com.github.nekolr.peashooter.api.sonarr.response.Series;
import com.github.nekolr.peashooter.api.themoviedb.TheMovieDbApi;
import com.github.nekolr.peashooter.api.themoviedb.response.FindAliasTitle;
import com.github.nekolr.peashooter.api.themoviedb.response.FindById;
import com.github.nekolr.peashooter.entity.domain.DataSource;
import com.github.nekolr.peashooter.exception.ParseTitleException;
import com.github.nekolr.peashooter.parser.RawParser;
import com.github.nekolr.peashooter.rss.Enclosure;
import com.github.nekolr.peashooter.rss.Item;
import com.github.nekolr.peashooter.rss.convertor.RssConvertor;
import com.github.nekolr.peashooter.rss.loader.RssLoader;
import com.github.nekolr.peashooter.rss.writer.RssWriter;
import com.github.nekolr.peashooter.service.IDataSourceService;
import com.github.nekolr.peashooter.service.IRawParserService;
import com.github.nekolr.peashooter.util.*;
import com.rometools.rome.feed.synd.SyndEnclosure;
import com.rometools.rome.feed.synd.SyndEntry;
import com.rometools.rome.feed.synd.SyndFeed;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static com.github.nekolr.peashooter.constant.Peashooter.*;

@Slf4j
@Component
@RequiredArgsConstructor
public class RawParserServiceImpl implements IRawParserService {

    private static final String DEFAULT_LANGUAGE = "Chinese";
    private static final String DEFAULT_QUALITY = "WEBDL-1080p";
    private static final List<String> EXCLUDE_SOURCES = List.of("CR", "BILIBILI", "ABEMA"); // 排除的源
    private static final Map<String, Integer> SOURCE_WEIGHT_MAP = Map.of("BAHA", 0, "WEB", 1, "B-GLOBAL", 2); // 源优先级权重，越小越高
    private static final long DEFAULT_VALID_SECONDS = 432000; // 5 天

    private static final String SONARR_ID_ALIAS_TITLE_CACHED_FILE_PATH = HOME_DIR + File.separator + "sonarr-id-alias-title-cached.json";

    private String automatedRssFileSignature = "0";

    private final Map<String, List<FindAliasTitle.Title>> sonarrIdTitleMap = new ConcurrentHashMap<>();

    private final RssLoader rssLoader;
    private final RssWriter rssWriter;
    private final SonarrV3Api sonarrV3Api;
    private final RssConvertor rssConvertor;
    private final TheMovieDbApi theMovieDbApi;
    private final ResolvePubDateUtil resolvePubDateUtil;
    private final IDataSourceService dataSourceService;

    /**
     * 自动解析所有数据源中的剧集信息，全量重建自动分组的 rss。
     * 遍历每个数据源解析出的条目统一合并后再做优先级过滤与去重，避免多数据源互相覆盖。
     */
    @Override
    public void autoParseAll() {
        List<Series> monitoredSeries = this.getMonitoredSeries();
        if (Objects.isNull(monitoredSeries)) {
            log.warn("无法获取 Sonarr 剧集列表，保留现有自动分组 RSS");
            return;
        }
        if (!monitoredSeries.isEmpty()) {
            this.cachedSonarrIdTitleMap(monitoredSeries);
        }

        // 方法级缓存：同一次解析中对同一剧集只调用一次 Sonarr API
        Map<String, Series> seriesCache = new HashMap<>();

        List<Item> items = new ArrayList<>();
        List<DataSource> dataSources = dataSourceService.findAll();
        int failedSources = 0;
        int totalEntries = 0;
        int failedEntries = 0;
        if (!monitoredSeries.isEmpty()) {
            for (DataSource dataSource : dataSources) {
                Long datasourceId = dataSource.getId();
                try {
                    String rss = rssLoader.loadFromFile(getDatasourceRssFilepath(datasourceId));
                    SyndFeed syndFeed = FeedUtils.getFeed(rss);
                    List<SyndEntry> entryList = FeedUtils.getEntries(syndFeed);
                    if (CollectionUtils.isEmpty(entryList)) {
                        continue;
                    }
                    ParseBatchResult batchResult = this.parseEntries(entryList, monitoredSeries, seriesCache);
                    items.addAll(batchResult.items());
                    totalEntries += entryList.size();
                    failedEntries += batchResult.failedCount();
                } catch (Exception e) {
                    failedSources++;
                    // 单个数据源解析失败不影响其他数据源
                    log.warn("解析数据源 {} 的 rss 失败，跳过", datasourceId, e);
                }
            }
        }

        // 所有数据源均读取失败，或全部条目均发生解析异常时不覆盖已有结果，避免瞬时故障清空自动订阅
        if (!monitoredSeries.isEmpty() && !dataSources.isEmpty() && failedSources == dataSources.size()) {
            log.warn("全部 {} 个数据源解析失败，保留现有自动分组 RSS", failedSources);
            return;
        }
        if (totalEntries > 0 && failedEntries == totalEntries) {
            log.warn("全部 {} 条 RSS 条目均解析异常，保留现有自动分组 RSS", totalEntries);
            return;
        }

        // 根据源优先级，排除掉不需要的源
        if (!items.isEmpty()) {
            items = this.filterItemsBySourcePriority(items);
        }

        // 若部分数据源读取失败，合并已有 automated.xml 中未冲突（按 guid）的旧条目，避免丢弃故障源历史记录
        if (failedSources > 0) {
            items = this.mergeExistingAutomatedItems(items);
        }

        String xml = rssConvertor.combine(items, null);
        String signature = Md5Util.md5(xml);

        synchronized (this) {
            if (!signature.equals(automatedRssFileSignature)) {
                // 先写盘成功后再推进签名，避免写盘失败后后续刷新被误判为无变化
                rssWriter.write(xml, getAutomatedGroupRssFilepath());
                automatedRssFileSignature = signature;
            }
        }
    }

    /**
     * 当部分数据源失败时，保留现有 automated.xml 中 guid 与标准化集标题均不在本次健康源结果内的旧条目
     * （同一集已有更高优先级新种时按 title 去重，避免产生重复集）
     */
    private List<Item> mergeExistingAutomatedItems(List<Item> freshItems) {
        List<Item> merged = new ArrayList<>(freshItems);
        Set<String> existingGuids = freshItems.stream()
                .map(Item::guid)
                .filter(StringUtils::hasText)
                .collect(Collectors.toCollection(HashSet::new));
        Set<String> existingTitles = freshItems.stream()
                .map(Item::title)
                .filter(StringUtils::hasText)
                .collect(Collectors.toCollection(HashSet::new));
        try {
            String existingXml = rssLoader.loadFromFile(getAutomatedGroupRssFilepath());
            if (!StringUtils.hasText(existingXml)) {
                return merged;
            }
            SyndFeed existingFeed = FeedUtils.getFeed(existingXml);
            for (SyndEntry entry : FeedUtils.getEntries(existingFeed)) {
                String guid = FeedUtils.getUri(entry);
                String title = FeedUtils.getTitle(entry);
                if ((StringUtils.hasText(guid) && existingGuids.contains(guid))
                        || (StringUtils.hasText(title) && existingTitles.contains(title))) {
                    continue;
                }
                String link = FeedUtils.getLink(entry);
                if (!StringUtils.hasText(title) || !StringUtils.hasText(link)) {
                    continue;
                }
                List<SyndEnclosure> enclosures = FeedUtils.getEnclosures(entry);
                Enclosure enclosure;
                if (!CollectionUtils.isEmpty(enclosures) && StringUtils.hasText(enclosures.getFirst().getUrl())) {
                    SyndEnclosure first = enclosures.getFirst();
                    enclosure = new Enclosure(first.getUrl(), first.getLength(), first.getType());
                } else {
                    enclosure = new Enclosure(link, 0L, null);
                }
                merged.add(new Item(title, link, FeedUtils.getPublishedDate(entry), guid, enclosure, null, 0, 0, null));
                if (StringUtils.hasText(guid)) {
                    existingGuids.add(guid);
                }
                existingTitles.add(title);
            }
        } catch (Exception e) {
            log.warn("读取现有自动分组 RSS 合并旧条目失败，仅写入健康源结果", e);
        }
        return merged;
    }

    /**
     * 解析一批 RSS 条目，返回匹配到的 Item 列表与解析失败条数
     */
    private ParseBatchResult parseEntries(List<SyndEntry> entryList, List<Series> monitoredSeries, Map<String, Series> seriesCache) {
        List<Item> items = new ArrayList<>();
        int failedCount = 0;
        for (SyndEntry entry : entryList) {
            String title = FeedUtils.getTitle(entry);
            try {
                log.info("开始解析种子标题: {}", title);
                RawParser.Episode episode = RawParser.parse(title);
                if (Objects.nonNull(episode.source())) {
                    if (EXCLUDE_SOURCES.contains(episode.source().toUpperCase())) {
                        log.info("跳过 {} 源，通过种子标题解析出的信息为: {}", String.join(",", EXCLUDE_SOURCES), episode);
                        continue;
                    }
                }
                String episodeName = episode.titleInfo().name();
                boolean matched = false;

                // 对所有 series 的 title 做精确匹配（忽略大小写）
                for (Series series : monitoredSeries) {
                    if (equalsTitle(episodeName, series.title())) {
                        log.info("直接匹配剧集: {}, 通过种子标题解析出的信息为: {}", series.title(), episode);
                        Item item = this.parseEntry(entry, series, episode, seriesCache);
                        if (item != null) {
                            items.add(item);
                            matched = true;
                            break;
                        }
                    }
                }

                // 如果 title 没有精确匹配，对所有 series 的别名做精确匹配
                if (!matched) {
                    for (Series series : monitoredSeries) {
                        List<FindAliasTitle.Title> aliasTitleList = this.sonarrIdTitleMap.get(series.id());
                        if (aliasTitleList == null) continue;
                        String[] aliasTitles = aliasTitleList.stream()
                                .map(FindAliasTitle.Title::title).toArray(String[]::new);
                        if (equalsTitle(episodeName, aliasTitles)) {
                            log.info("别名直接匹配剧集: {}, 通过种子标题解析出的信息为: {}", series.title(), episode);
                            Item item = this.parseEntry(entry, series, episode, seriesCache);
                            if (item != null) {
                                items.add(item);
                                matched = true;
                                break;
                            }
                        }
                    }
                }

                // 模糊匹配（仅在精确匹配全部失败时，择优取最高分剧集，避免一条种子同时命中多部剧）
                if (!matched) {
                    Series bestSeries = null;
                    int bestScore = 0;
                    boolean matchedByAlias = false;
                    for (Series series : monitoredSeries) {
                        int titleScore = this.bestSimilarScore(episodeName, series.title());
                        if (titleScore > bestScore) {
                            bestScore = titleScore;
                            bestSeries = series;
                            matchedByAlias = false;
                        }
                        List<FindAliasTitle.Title> aliasTitleList = this.sonarrIdTitleMap.get(series.id());
                        if (aliasTitleList != null) {
                            String[] aliasTitles = aliasTitleList.stream()
                                    .map(FindAliasTitle.Title::title).toArray(String[]::new);
                            int aliasScore = this.bestSimilarScore(episodeName, aliasTitles);
                            if (aliasScore > bestScore) {
                                bestScore = aliasScore;
                                bestSeries = series;
                                matchedByAlias = true;
                            }
                        }
                    }
                    if (bestSeries != null) {
                        log.info("{}模糊匹配剧集: {} (score={}), 通过种子标题解析出的信息为: {}",
                                matchedByAlias ? "别名" : "", bestSeries.title(), bestScore, episode);
                        Item item = this.parseEntry(entry, bestSeries, episode, seriesCache);
                        if (item != null) {
                            items.add(item);
                            matched = true;
                        }
                    }
                }

                if (!matched) {
                    log.warn("未匹配到剧集，通过种子标题解析出的信息为: {}", episode);
                }

            } catch (ParseTitleException e) {
                // 非标准/公告类标题无法解析属于正常情况，不计入意外异常失败数
                log.error("解析标题失败: {}", title);
            } catch (Exception e) {
                failedCount++;
                // 单个条目解析失败不影响后续条目
                log.warn("处理条目 [{}] 失败，跳过", title, e);
            }
        }
        return new ParseBatchResult(items, failedCount);
    }

    /**
     * 根据源优先级，排除掉不需要的源
     *
     * @param items 待过滤的剧集条目
     * @return 过滤后的剧集条目
     */
    private List<Item> filterItemsBySourcePriority(List<Item> items) {
        List<Item> filteredItems = new ArrayList<>();

        Map<GroupKey, List<Item>> groupedItems = items.stream()
                .collect(Collectors.groupingBy(item -> new GroupKey(item.seriesId(), item.seasonNum(), item.episodeNum())));

        for (Map.Entry<GroupKey, List<Item>> entry : groupedItems.entrySet()) {
            List<Item> seriesItems = entry.getValue();

            // 按源优先级过滤：同时命中多个关键字时取最高优先级（权重最小）
            Optional<Item> highestPriorityItem = seriesItems.stream()
                    .filter(item -> Objects.nonNull(item.source()))
                    .min(Comparator.comparingInt(item -> {
                        String upperSource = item.source().toUpperCase(Locale.ROOT);
                        return SOURCE_WEIGHT_MAP.entrySet().stream()
                                .filter(e -> upperSource.contains(e.getKey()))
                                .mapToInt(Map.Entry::getValue)
                                .min()
                                .orElse(Integer.MAX_VALUE);
                    }));

            if (highestPriorityItem.isPresent()) {
                filteredItems.add(highestPriorityItem.get());
            } else {
                // 来到这里，说明来源为空，选择发布时间最晚的（null 安全）
                seriesItems.stream()
                        .filter(item -> Objects.isNull(item.source()))
                        .max(Comparator.comparing(Item::pubDate, Comparator.nullsFirst(Comparator.naturalOrder())))
                        .ifPresent(filteredItems::add);
            }
        }

        return filteredItems;
    }

    private Optional<SonarrIdAliasTitle> getSonarrIdAliasTitle(Series series) {
        Optional<FindById.TvResult> tvResultOp = Optional.empty();
        if (StringUtils.hasText(series.imdbId())) {
            tvResultOp = theMovieDbApi.findByImdbId(series.imdbId());
        }
        if (tvResultOp.isEmpty() && Objects.nonNull(series.tvdbId())) {
            tvResultOp = theMovieDbApi.findByTvdbId(String.valueOf(series.tvdbId()));
        }

        if (tvResultOp.isPresent()) {
            List<FindAliasTitle.Title> titleList = theMovieDbApi.findAliasTitles(tvResultOp.get().id());
            if (!titleList.isEmpty()) {
                return Optional.of(new SonarrIdAliasTitle(series.id(), titleList));
            }
        }

        return Optional.of(new SonarrIdAliasTitle(series.id(), Collections.emptyList()));
    }

    private synchronized void cachedSonarrIdTitleMap(List<Series> monitoredSeries) {
        // 加载缓存文件（文件损坏时按缓存失效重建，不阻断主流程）
        SonarrIdAliasTitleCached cached = null;
        Path cachePath = Paths.get(SONARR_ID_ALIAS_TITLE_CACHED_FILE_PATH);
        if (Files.exists(cachePath)) {
            try {
                String json = Files.readString(cachePath, StandardCharsets.UTF_8);
                cached = JacksonUtils.tryParse(() ->
                        JacksonUtils.getObjectMapper().readValue(json, SonarrIdAliasTitleCached.class));
            } catch (Exception e) {
                log.warn("解析 Sonarr 别名缓存文件失败，将重新拉取重建缓存", e);
            }
        }

        // 判断缓存是否有效（存在且未过期）
        boolean cacheValid = cached != null
                && cached.timestamp() != null
                && cached.titles() != null
                && cached.timestamp().plusSeconds(DEFAULT_VALID_SECONDS).isAfter(Instant.now());

        Map<String, List<FindAliasTitle.Title>> cachedMap = Collections.emptyMap();
        if (cacheValid) {
            cachedMap = cached.titles().stream()
                    .filter(t -> Objects.nonNull(t.titles))
                    .collect(Collectors.toMap(SonarrIdAliasTitle::sonarrId, SonarrIdAliasTitle::titles, (v1, _) -> v1));
        }

        List<SonarrIdAliasTitle> newTitles = new ArrayList<>();
        boolean needWrite = !cacheValid;

        for (Series series : monitoredSeries) {
            if (cacheValid && cachedMap.containsKey(series.id())) {
                // 使用缓存
                List<FindAliasTitle.Title> titleList = cachedMap.get(series.id());
                sonarrIdTitleMap.put(series.id(), titleList);
                newTitles.add(new SonarrIdAliasTitle(series.id(), titleList));
            } else {
                // 从 TheMovieDB 获取
                Optional<SonarrIdAliasTitle> sonarrIdAliasTitle = this.getSonarrIdAliasTitle(series);
                List<FindAliasTitle.Title> titleList = sonarrIdAliasTitle
                        .map(SonarrIdAliasTitle::titles)
                        .orElse(Collections.emptyList());
                sonarrIdTitleMap.put(series.id(), titleList);
                newTitles.add(new SonarrIdAliasTitle(series.id(), titleList));
                needWrite = true;
            }
        }

        // 缓存无效或有新增数据时，写入缓存文件
        if (needWrite) {
            SonarrIdAliasTitleCached newCached = new SonarrIdAliasTitleCached(newTitles, Instant.now());
            this.writeCacheFile(newCached);
        }
    }

    private void writeCacheFile(SonarrIdAliasTitleCached cached) {
        try {
            String json = JacksonUtils.tryParse(() ->
                    JacksonUtils.getObjectMapper().writeValueAsString(cached));
            Path cachePath = Paths.get(SONARR_ID_ALIAS_TITLE_CACHED_FILE_PATH);
            FileUtils.writeStringAtomically(cachePath, json);
        } catch (IOException e) {
            log.error("写入缓存文件失败", e);
            throw new RuntimeException(e);
        }
    }

    private boolean equalsTitle(String title, String... titles) {
        if (Objects.isNull(title) || Objects.isNull(titles)) {
            return false;
        }
        for (String t : titles) {
            if (title.equalsIgnoreCase(t)) {
                return true;
            }
        }
        return false;
    }

    private int bestSimilarScore(String title, String... titles) {
        if (Objects.isNull(title) || Objects.isNull(titles)) {
            return 0;
        }
        String lowerTitle = title.toLowerCase(Locale.ROOT);
        int best = 0;
        for (String t : titles) {
            if (Objects.isNull(t)) {
                continue;
            }
            int score = FuzzUtil.scoreIfSimilar(lowerTitle, t.toLowerCase(Locale.ROOT));
            if (score > best) {
                best = score;
            }
        }
        return best;
    }

    /**
     * 解析 RSS 条目并转换为 Item 对象
     */
    private Item parseEntry(SyndEntry entry, Series series, RawParser.Episode episode, Map<String, Series> seriesCache) {

        int episodeNum = episode.episodeInfo().episode();
        int seasonNum = episode.seasonInfo().season();

        String episodeNumStr = String.valueOf(episodeNum);

        // 如果不是第一季，则可能需要计算相对集数（区别于绝对集数）
        if (seasonNum > 1) {
            // 优先走缓存，避免同一次解析中对同一剧集重复调用 Sonarr API
            Series seriesDetail = seriesCache.computeIfAbsent(series.id(), sonarrV3Api::getSeries);
            if (Objects.nonNull(seriesDetail) && !CollectionUtils.isEmpty(seriesDetail.seasons())) {
                int preEpisodeNumbers = seriesDetail.seasons().stream()
                        // 去掉特典
                        .filter(season -> !season.seasonNumber().equals(0))
                        .sorted(Comparator.comparing(Series.Season::seasonNumber))
                        .limit(episode.seasonInfo().season() - 1)
                        // statistics 可能为 null，按 0 处理
                        .map(season -> Objects.nonNull(season.statistics())
                                ? season.statistics().totalEpisodeCount() : null)
                        .filter(Objects::nonNull)
                        .reduce(0, Integer::sum);
                if (episode.episodeInfo().episode() > preEpisodeNumbers) {
                    // 计算相对集数
                    int relativeEpisode = episodeNum - preEpisodeNumbers;
                    episodeNumStr = String.valueOf(relativeEpisode);
                    log.info("计算相对集数: {}, 原集数: {}, 计算后集数: {}", series.title(), episodeNum, relativeEpisode);
                }
            }
        }

        String title = EpisodeTitleUtil.formatEpisodeTitle(series.title(), seasonNum, episodeNumStr, DEFAULT_LANGUAGE, DEFAULT_QUALITY);

        String link = FeedUtils.getLink(entry);
        String guid = FeedUtils.getUri(entry);

        if (!StringUtils.hasText(link)) {
            return null;
        }

        Date pubDate = resolvePubDateUtil.resolvePubDate(entry);

        List<SyndEnclosure> enclosures = FeedUtils.getEnclosures(entry);
        SyndEnclosure first = null;
        if (!CollectionUtils.isEmpty(enclosures)) {
            first = enclosures.getFirst();
        }

        // 没有 enclosure 时回退用条目链接构造，连链接也没有则放弃
        Enclosure enclosure;
        if (Objects.nonNull(first) && StringUtils.hasText(first.getUrl())) {
            enclosure = new Enclosure(first.getUrl(), first.getLength(), first.getType());
        } else if (StringUtils.hasText(link)) {
            log.warn("条目 [{}] 缺少 enclosure，回退使用条目链接", title);
            enclosure = new Enclosure(link, null, null);
        } else {
            log.warn("条目 [{}] 既没有 enclosure 也没有链接，跳过", title);
            return null;
        }
        return new Item(title, link, pubDate, guid, enclosure, series.id(), seasonNum, Integer.parseInt(episodeNumStr), episode.source());
    }

    /**
     * 获取 Sonarr 中监控的剧集列表；Sonarr 不可用时返回 null（区别于 0 个监控剧集的空列表）
     */
    private List<Series> getMonitoredSeries() {
        List<Series> seriesList = sonarrV3Api.getSeriesList();
        if (Objects.isNull(seriesList)) {
            return null;
        }
        if (seriesList.isEmpty()) {
            return Collections.emptyList();
        }
        return seriesList.stream().filter(Series::monitored).collect(Collectors.toList());
    }

    private record ParseBatchResult(List<Item> items, int failedCount) {

    }

    /**
     * 缓存 Sonarr ID 和别名标题的映射关系
     *
     * @param titles
     * @param timestamp
     */
    private record SonarrIdAliasTitleCached(List<SonarrIdAliasTitle> titles, Instant timestamp) {

    }

    /**
     * 剧集条目的分组 key（避免直接字符串拼接导致的 key 冲突）
     */
    private record GroupKey(String seriesId, int seasonNum, int episodeNum) {

    }

    /**
     * Sonarr ID 和别名标题的映射关系
     *
     * @param sonarrId
     * @param titles
     */
    private record SonarrIdAliasTitle(String sonarrId, List<FindAliasTitle.Title> titles) {

    }
}
