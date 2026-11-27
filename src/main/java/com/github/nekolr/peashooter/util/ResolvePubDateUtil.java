package com.github.nekolr.peashooter.util;

import com.github.nekolr.peashooter.rss.convertor.resolver.PubDateResolver;
import com.github.nekolr.peashooter.rss.convertor.resolver.PubDateType;
import com.rometools.rome.feed.synd.SyndEntry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
public class ResolvePubDateUtil {

    private Map<String, PubDateResolver> resolverMap;

    @Autowired
    private void setResolverMap(List<PubDateResolver> resolvers) {
        resolverMap = resolvers.stream().collect(Collectors.toMap(PubDateResolver::getType, r -> r));
    }

    /**
     * 解析发布时间：直接按 XML 结构优先探测 {@code <torrent><pubDate>} 扩展节点，缺失或无法解析时回退到标准 {@code <pubDate>}。
     * <p>
     * 刻意不通过硬编码域名（如 mikanani.me）区分来源，以兼容蜜柑镜像站（如 mikanime.tv）或自建反代地址。
     */
    public Date resolvePubDate(SyndEntry entry) {
        Date date = resolverMap.get(PubDateType.MI_KAN.getType()).resolver(entry);
        return date != null ? date : resolverMap.get(PubDateType.DEFAULT.getType()).resolver(entry);
    }

}
