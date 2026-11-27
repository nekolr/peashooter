package com.github.nekolr.peashooter.service.impl;

import com.github.nekolr.peashooter.config.SettingsManager;
import com.github.nekolr.peashooter.controller.cmd.group.SaveGroupCmd;
import com.github.nekolr.peashooter.controller.cmd.group.GetGroupListCmd;
import com.github.nekolr.peashooter.controller.vo.group.GroupVo;
import com.github.nekolr.peashooter.entity.domain.Group;
import com.github.nekolr.peashooter.entity.domain.GroupDataSource;
import com.github.nekolr.peashooter.entity.mapper.GroupMapper;
import com.github.nekolr.peashooter.exception.BusinessException;
import com.github.nekolr.peashooter.repository.GroupRepository;
import com.github.nekolr.peashooter.rss.Item;
import com.github.nekolr.peashooter.rss.convertor.ConvertContext;
import com.github.nekolr.peashooter.rss.convertor.Matcher;
import com.github.nekolr.peashooter.rss.convertor.RssConvertor;
import com.github.nekolr.peashooter.rss.loader.RssLoader;
import com.github.nekolr.peashooter.rss.writer.RssWriter;
import com.github.nekolr.peashooter.service.IGroupDataSourceService;
import com.github.nekolr.peashooter.service.IGroupService;
import com.github.nekolr.peashooter.util.FeedUtils;
import com.github.nekolr.peashooter.util.JacksonUtils;
import com.rometools.rome.feed.synd.SyndEntry;
import com.rometools.rome.feed.synd.SyndFeed;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheConfig;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.data.domain.Example;
import org.springframework.data.domain.ExampleMatcher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;

import static com.github.nekolr.peashooter.constant.Peashooter.*;
import static com.github.nekolr.peashooter.constant.Peashooter.RSS_DESCRIPTION;

@Slf4j
@Service
@CacheConfig(cacheNames = "group")
@RequiredArgsConstructor
public class GroupServiceImpl implements IGroupService {

    private final RssWriter rssWriter;
    private final RssLoader rssLoader;
    private final GroupMapper groupMapper;
    private final RssConvertor rssConvertor;
    private final GroupRepository groupRepository;
    private final SettingsManager settingsManager;
    private final IGroupDataSourceService gdService;

    @Override
    @Transactional(rollbackFor = Exception.class)
    @Caching(evict = {@CacheEvict(key = "'all'"), @CacheEvict(key = "#p0")})
    public void removeById(Long id) {
        groupRepository.deleteById(id);
        List<GroupDataSource> groupDataSources = gdService.getByGroupId(id);
        if (!CollectionUtils.isEmpty(groupDataSources)) {
            gdService.deleteList(groupDataSources);
        }
        // 删除本地的分组 rss 文件，失败仅记 warn 不阻断
        try {
            Files.deleteIfExists(Paths.get(getGroupRssFilepath(id)));
        } catch (IOException e) {
            log.warn("删除分组 {} 的 rss 文件失败", id, e);
        }
    }

    @Override
    @Cacheable(key = "#p0")
    public GroupVo getById(Long id) {
        Group group = groupRepository.findById(id).orElse(null);
        if (Objects.isNull(group)) {
            throw new BusinessException("分组不存在，id: " + id);
        }

        List<GroupDataSource> gdList = gdService.getByGroupId(group.getId());
        List<Long> dsList = gdList.stream().map(GroupDataSource::getDatasourceId).toList();
        GroupVo groupVo = groupMapper.toVo(group);
        groupVo.setDataSourceIds(dsList.toArray(new Long[0]));
        groupVo.setMatchers(parseMatchers(group.getMatchersJson()));
        return groupVo;
    }

    @Override
    public Page<GroupVo> findAllByPage(GetGroupListCmd cmd, Pageable pageable) {
        Group group = new Group();
        String groupName = cmd.groupName();
        if (StringUtils.hasText(groupName)) {
            group.setName(groupName);
        }
        ExampleMatcher matcher = ExampleMatcher.matching()
                .withNullHandler(ExampleMatcher.NullHandler.IGNORE)
                .withMatcher("name", ExampleMatcher.GenericPropertyMatcher.of(ExampleMatcher.StringMatcher.CONTAINING));
        Page<Group> page = groupRepository.findAll(Example.of(group, matcher), pageable);
        List<Group> list = page.getContent();

        String mappingUrl = settingsManager.get().getBasic().getMappingUrl();
        List<GroupVo> voList = list.stream().map(e -> {
            GroupVo vo = groupMapper.toVo(e);
            vo.setRssLink(getGroupRssFileUrl(mappingUrl, e.getId()));
            return vo;
        }).toList();

        return new org.springframework.data.domain.PageImpl<>(voList, pageable, page.getTotalElements());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @Caching(evict = {@CacheEvict(key = "'all'"), @CacheEvict(key = "#p0.id", condition = "#p0.id != null")})
    public void saveGroup(SaveGroupCmd saveGroupCmd) {
        Group group = groupMapper.toDomain(saveGroupCmd);

        List<Matcher> matchersToSave = CollectionUtils.isEmpty(saveGroupCmd.matchers())
                ? Collections.emptyList()
                : saveGroupCmd.matchers();
        group.setMatchersJson(JacksonUtils.tryParse(() ->
                JacksonUtils.getObjectMapper().writeValueAsString(matchersToSave)));

        group.setUpdateTime(new Date());
        groupRepository.save(group);

        if (Objects.nonNull(group.getId())) {
            List<GroupDataSource> needDelList = gdService.getByGroupId(group.getId());
            gdService.deleteList(needDelList);
        }

        Long[] dataSourceIds = saveGroupCmd.dataSourceIds();
        if (Objects.nonNull(dataSourceIds) && dataSourceIds.length > 0) {
            Arrays.stream(dataSourceIds).forEach(id -> {
                GroupDataSource groupDataSource = new GroupDataSource();
                groupDataSource.setGroupId(group.getId());
                groupDataSource.setDatasourceId(id);
                gdService.save(groupDataSource);
            });
        }
        this.refreshRss(group.getId());
    }

    @Override
    public void refreshRss(Long id) {
        Group group = this.groupRepository.findById(id).orElse(null);
        if (Objects.isNull(group)) {
            return;
        }
        List<Matcher> matchers = parseMatchers(group.getMatchersJson());

        List<Item> items = new ArrayList<>();
        ConvertContext convertContext = ConvertContext.builder()
                .groupId(group.getId())
                .referenceId(group.getReferenceId())
                .quality(group.getQuality())
                .language(group.getLanguage())
                .matchers(matchers)
                .build();

        List<GroupDataSource> groupDataSources = gdService.getByGroupId(group.getId());
        for (GroupDataSource ds : groupDataSources) {
            try {
                String rss = rssLoader.loadFromFile(getDatasourceRssFilepath(ds.getDatasourceId()));
                SyndFeed syndFeed = FeedUtils.getFeed(rss);
                List<SyndEntry> entryList = FeedUtils.getEntries(syndFeed);
                if (!CollectionUtils.isEmpty(entryList)) {
                    for (SyndEntry entry : entryList) {
                        try {
                            Item item = rssConvertor.convert(entry, convertContext);
                            if (Objects.nonNull(item)) {
                                items.add(item);
                            }
                        } catch (Exception e) {
                            log.warn("分组 {} 转换条目 [{}] 失败，跳过", group.getId(), FeedUtils.getTitle(entry), e);
                        }
                    }
                }
            } catch (Exception e) {
                // 单个数据源加载失败不影响其他数据源
                log.warn("加载数据源 {} 的 rss 失败，跳过", ds.getDatasourceId(), e);
            }
        }
        String xml = rssConvertor.combine(items, group.getId());
        rssWriter.write(xml, getGroupRssFilepath(group.getId()));
    }

    private List<Matcher> parseMatchers(String matchersJson) {
        if (!StringUtils.hasText(matchersJson)) {
            return Collections.emptyList();
        }
        return JacksonUtils.tryParse(() ->
                JacksonUtils.getObjectMapper().readValue(matchersJson,
                        JacksonUtils.getObjectMapper().getTypeFactory().constructCollectionType(List.class, Matcher.class)));
    }

    @Override
    public String getRss(String filename) {
        String filepath = getGroupRssFilepath(filename);
        if (!Files.exists(Paths.get(filepath))) {
            return null;
        }
        return rssLoader.loadFromFile(filepath);
    }

    @Override
    public String getAllRss() {
        List<Group> groupList = this.groupRepository.findAll();
        List<SyndEntry> entryList = new ArrayList<>();
        String mappingUrl = settingsManager.get().getBasic().getMappingUrl();
        for (Group group : groupList) {
            entryList.addAll(rssLoader.loadEntriesFromFile(getGroupRssFilepath(group.getId())));
        }

        // 先将分组转换的结果，按照发布时间去重，保留最新发布的
        entryList = this.distinctByPubDate(entryList);

        // 加上自动转换分组
        entryList.addAll(rssLoader.loadEntriesFromFile(getAutomatedGroupRssFilepath()));

        // 再将所有的条目去重，保留靠前的，也就是分组转换到的结果优先
        entryList = this.distinctByOrderAsc(entryList);

        SyndFeed syndFeed = FeedUtils.createFeed();
        FeedUtils.setFeedType(syndFeed, RSS_2_0);
        FeedUtils.setTitle(syndFeed, RSS_TITLE);
        FeedUtils.setLink(syndFeed, getAllGroupRssFileUrl(mappingUrl));
        FeedUtils.setDescription(syndFeed, RSS_DESCRIPTION);
        FeedUtils.setEntries(syndFeed, entryList);
        return FeedUtils.writeString(syndFeed);
    }

    /**
     * 按照发布时间去重，保留最新发布的；任一方的发布时间为 null 时保留先出现的，避免 NPE
     */
    private List<SyndEntry> distinctByPubDate(List<SyndEntry> entryList) {
        Map<String, SyndEntry> dictionary = new LinkedHashMap<>();
        for (SyndEntry entry : entryList) {
            String key = FeedUtils.getUri(entry);
            if (!dictionary.containsKey(key)) {
                dictionary.put(key, entry);
            } else {
                SyndEntry oldEntry = dictionary.get(key);
                Date oldDate = oldEntry.getPublishedDate();
                Date newDate = entry.getPublishedDate();
                if (Objects.nonNull(oldDate) && Objects.nonNull(newDate) && oldDate.before(newDate)) {
                    dictionary.put(key, entry);
                }
            }
        }
        return new ArrayList<>(dictionary.values());
    }

    /**
     * 按照元素顺序去重，保留靠前的
     */
    private List<SyndEntry> distinctByOrderAsc(List<SyndEntry> entryList) {
        Map<String, SyndEntry> dictionary = new LinkedHashMap<>();
        for (SyndEntry entry : entryList) {
            String key = FeedUtils.getUri(entry);
            if (!dictionary.containsKey(key)) {
                dictionary.put(key, entry);
            }
        }
        return new ArrayList<>(dictionary.values());
    }
}
