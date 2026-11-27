package com.github.nekolr.peashooter.service.impl;

import com.github.nekolr.peashooter.controller.cmd.datasource.GetDataSourceListCmd;
import com.github.nekolr.peashooter.controller.cmd.datasource.TestRegexpCmd;
import com.github.nekolr.peashooter.controller.vo.datasource.ItemTitleVo;
import com.github.nekolr.peashooter.controller.vo.datasource.MatchResultVo;
import com.github.nekolr.peashooter.entity.domain.DataSource;
import com.github.nekolr.peashooter.entity.domain.GroupDataSource;
import com.github.nekolr.peashooter.exception.BusinessException;
import com.github.nekolr.peashooter.job.datasource.DataSourceRssRefreshJobManager;
import com.github.nekolr.peashooter.repository.DataSourceRepository;
import com.github.nekolr.peashooter.rss.convertor.Matcher;
import com.github.nekolr.peashooter.rss.loader.RssLoader;
import com.github.nekolr.peashooter.rss.writer.RssWriter;
import com.github.nekolr.peashooter.service.IGroupDataSourceService;
import com.github.nekolr.peashooter.service.IDataSourceService;
import com.github.nekolr.peashooter.util.EpisodeTitleUtil;
import com.github.nekolr.peashooter.util.FeedUtils;
import com.github.nekolr.peashooter.util.FillUpZeroUtil;
import com.github.nekolr.peashooter.util.Md5Util;
import com.rometools.rome.feed.synd.SyndEntry;
import com.rometools.rome.feed.synd.SyndFeed;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheConfig;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.data.domain.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.github.nekolr.peashooter.constant.Peashooter.*;

@Slf4j
@Service
@CacheConfig(cacheNames = "dataSource")
@RequiredArgsConstructor
public class DataSourceServiceImpl implements IDataSourceService {

    private final RssWriter rssWriter;
    private final RssLoader rssLoader;
    private final DataSourceRssRefreshJobManager jobManager;
    private final DataSourceRepository dataSourceRepository;
    private final IGroupDataSourceService gdService;
    /**
     * 按数据源 ID 互斥刷新，防止手动刷新与 Quartz 定时任务并发写同一数据源的 DB 记录与 XML 文件
     */
    private final ConcurrentHashMap<Long, ReentrantLock> refreshLocks = new ConcurrentHashMap<>();

    @Override
    @Cacheable(key = "'all'")
    public List<DataSource> findAll() {
        return dataSourceRepository.findAll();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @Caching(evict = {@CacheEvict(key = "'all'"), @CacheEvict(key = "#p0")})
    public void removeById(Long id) {
        // 仍被分组引用的数据源不允许删除（分组正则配置价值高，避免误删）
        List<GroupDataSource> references = gdService.getByDatasourceId(id);
        if (!CollectionUtils.isEmpty(references)) {
            throw new BusinessException("该数据源仍被 " + references.size() + " 个分组使用，请先解除关联");
        }
        dataSourceRepository.deleteById(id);
        boolean success = jobManager.removeJob(String.valueOf(id));
        if (!success) {
            throw new RuntimeException("删除任务失败");
        }
        // 删除本地缓存的数据源 rss 文件，失败仅记 warn 不阻断
        try {
            Files.deleteIfExists(Paths.get(getDatasourceRssFilepath(id)));
        } catch (IOException e) {
            log.warn("删除数据源 {} 的 rss 缓存文件失败", id, e);
        }
        refreshLocks.remove(id);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @CacheEvict(key = "'all'")
    public DataSource save(DataSource dataSource) {
        // 校验刷新间隔：缺失或非正数时直接报错，避免出现保存成功但永不刷新的静默失效
        Integer refreshSeconds = dataSource.getRefreshSeconds();
        if (Objects.isNull(refreshSeconds) || refreshSeconds <= 0) {
            throw new IllegalArgumentException("刷新间隔必须为正整数秒");
        }

        DataSource saved = dataSourceRepository.save(dataSource);
        Long savedId = saved.getId();
        Integer savedRefreshSeconds = saved.getRefreshSeconds();
        Runnable reschedule = () -> {
            if (Objects.nonNull(savedId)) {
                jobManager.removeJob(String.valueOf(savedId));
            }
            jobManager.addJob(savedId, savedRefreshSeconds);
        };
        // 事务提交后再注册 Quartz 任务，避免 .startNow() 在事务未提交前就查库导致读不到最新数据，
        // 同时也避免事务回滚时误删已有任务
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        reschedule.run();
                    } catch (Exception e) {
                        log.error("数据源 {} 已提交入库，但重新调度定时刷新任务失败", savedId, e);
                        throw e;
                    }
                }
            });
        } else {
            reschedule.run();
        }
        return saved;
    }

    @Override
    public Page<DataSource> findAllByPage(GetDataSourceListCmd cmd, Pageable pageable) {
        DataSource dataSource = new DataSource();
        String dataSourceName = cmd.dataSourceName();
        if (StringUtils.hasText(dataSourceName)) {
            dataSource.setName(dataSourceName);
        }
        ExampleMatcher matcher = ExampleMatcher.matching()
                .withNullHandler(ExampleMatcher.NullHandler.IGNORE)
                .withMatcher("name", ExampleMatcher.GenericPropertyMatcher.of(ExampleMatcher.StringMatcher.CONTAINING));
        return dataSourceRepository.findAll(Example.of(dataSource, matcher), pageable);
    }

    @Override
    @Caching(evict = {@CacheEvict(key = "'all'"), @CacheEvict(key = "#p0")})
    public boolean refreshRss(Long id) {
        if (Objects.isNull(id)) {
            return false;
        }
        ReentrantLock lock = refreshLocks.computeIfAbsent(id, _ -> new ReentrantLock());
        lock.lock();
        try {
            boolean refreshed = false;
            DataSource dataSource = dataSourceRepository.findById(id).orElse(null);
            if (Objects.nonNull(dataSource)) {
                String xml = rssLoader.load(dataSource.getSourceUrl(), Boolean.TRUE.equals(dataSource.getUseProxy()));
                if (Objects.nonNull(xml)) {
                    String sign = Md5Util.md5(xml);
                    if (!Objects.equals(sign, dataSource.getSignature())) {
                        dataSource.setSignature(sign);
                        this.dataSourceRepository.save(dataSource);
                        rssWriter.write(xml, getDatasourceRssFilepath(id));
                        refreshed = true;
                    }
                } else {
                    log.warn("加载数据源 {} 的 rss 失败，url: {}", id, dataSource.getSourceUrl());
                }
            }
            return refreshed;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<ItemTitleVo> getItemTitleList(Long id, String title) {
        DataSource dataSource = dataSourceRepository.findById(id).orElse(null);
        if (Objects.isNull(dataSource)) {
            return Collections.emptyList();
        } else {
            String xml = rssLoader.loadFromFile(getDatasourceRssFilepath(id));
            SyndFeed feed = FeedUtils.getFeed(xml);
            List<SyndEntry> entries = FeedUtils.getEntries(feed);
            List<ItemTitleVo> result = new ArrayList<>(entries.size());
            boolean findTitle = StringUtils.hasText(title); // 是否要查找标题
            int idx = 0;
            for (SyndEntry entry : entries) {
                String seriesTitle = FeedUtils.getTitle(entry);
                if (Objects.nonNull(seriesTitle)) {
                    if (!findTitle) {
                        result.add(new ItemTitleVo(++idx, seriesTitle));
                    } else {
                        if (seriesTitle.contains(title)) {
                            result.add(new ItemTitleVo(++idx, seriesTitle));
                        }
                    }
                }
            }
            return result;
        }
    }


    @Override
    public List<MatchResultVo> testRegexp(TestRegexpCmd cmd) {
        List<ItemTitleVo> itemTitleVos = new ArrayList<>(0);
        if (Objects.nonNull(cmd.dataSourceIds()) && cmd.dataSourceIds().length > 0) {
            Stream<ItemTitleVo> stream = Arrays.stream(cmd.dataSourceIds())
                    .flatMap(id -> getItemTitleList(Long.valueOf(id), null).stream());
            itemTitleVos = stream.toList();
        }
        int count = 0;
        Matcher matcher = cmd.matcher();
        if (Objects.isNull(matcher) || !StringUtils.hasText(matcher.regexp())) {
            throw new IllegalArgumentException("匹配器正则表达式不能为空");
        }
        Integer season = matcher.season();
        Integer episodeOffset = matcher.episodeOffset();
        int offset = Objects.requireNonNullElse(matcher.offset(), 0);
        Pattern pattern = Pattern.compile(matcher.regexp());
        List<MatchResultVo> matchResultVoList = new ArrayList<>();
        for (ItemTitleVo itemTitleVo : itemTitleVos) {
            String originTitle = itemTitleVo.title();
            if (Objects.isNull(originTitle) || offset < 0 || offset > originTitle.length()) {
                continue;
            }
            java.util.regex.Matcher m = pattern.matcher(originTitle);
            if (m.find(offset)) {
                String episodeNumStr = m.group(EPISODE_NUM_GROUP_NAME);
                // 校正后的集数
                int adjustedEpisodeNum = Integer.parseInt(episodeNumStr) + (episodeOffset != null ? episodeOffset : 0);
                String episodeNum = FillUpZeroUtil.fill(String.valueOf(adjustedEpisodeNum));
                // 格式化后的集标题
                String newTitle = EpisodeTitleUtil.formatEpisodeTitle(cmd.seriesTitle(), season, episodeNum, cmd.language(), cmd.quality());
                matchResultVoList.add(new MatchResultVo(++count, originTitle, newTitle, episodeNum));
            }
        }
        return matchResultVoList;
    }
}
