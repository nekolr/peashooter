package com.github.nekolr.peashooter.rss.loader;

import com.rometools.rome.feed.synd.SyndEntry;

import java.util.List;

/**
 * RSS 加载器
 */
public interface RssLoader {

    /**
     * 从 url 读取 rss
     *
     * @param url      远程 rss 地址
     * @param useProxy 是否使用代理
     * @return rss 内容
     */
    String load(String url, boolean useProxy);

    /**
     * 从文件读取 rss 内容
     *
     * @param filepath rss 文件地址
     * @return rss 文件内容
     */
    String loadFromFile(String filepath);

    /**
     * 安全读取并解析本地 RSS 文件为条目列表，文件不存在、内容为空或解析失败时返回空列表
     *
     * @param filepath rss 文件地址
     * @return 条目列表
     */
    List<SyndEntry> loadEntriesFromFile(String filepath);
}
