package com.github.nekolr.peashooter.config;

import com.github.nekolr.peashooter.util.FileUtils;
import com.github.nekolr.peashooter.util.JacksonUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.function.UnaryOperator;

import static com.github.nekolr.peashooter.constant.Peashooter.SETTINGS_DIR;
import static com.github.nekolr.peashooter.constant.Peashooter.SETTINGS_FILE_NAME;

@Component
public class SettingsManager {
    /**
     * volatile 保证读线程能及时看到 update() 的整体替换；
     * get() 返回的是当前快照，调用方不应原地修改子对象（应整体替换后 update）
     */
    private volatile Settings settings;

    /**
     * 获取全部配置
     */
    public Settings get() {
        return settings;
    }

    /**
     * 更新配置（先原子落盘再替换内存快照，避免写盘失败导致内存与磁盘不一致）
     */
    public synchronized void update(Settings settings) {
        this.dumpFile(settings);
        this.settings = settings;
    }

    /**
     * 在锁内基于当前快照原子执行读-改-写，避免并发修改不同配置分组时发生更新丢失
     */
    public synchronized Settings update(UnaryOperator<Settings> updater) {
        Settings next = updater.apply(this.settings);
        this.update(next);
        return next;
    }

    /**
     * 写配置文件
     */
    private void dumpFile(Settings target) {
        try {
            String prettyJson = JacksonUtils.tryParse(() ->
                    JacksonUtils.getObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(target));
            Path filepath = Paths.get(SETTINGS_DIR + SETTINGS_FILE_NAME);
            FileUtils.writeStringAtomically(filepath, prettyJson);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * 验证 apiKey
     */
    public boolean validApiKey(String apiKey) {
        if (StringUtils.hasText(apiKey)) {
            // 常量时间比较，避免时序攻击逐位猜测 api key
            String stored = settings.getBasic().getApiKey();
            return stored != null && MessageDigest.isEqual(
                    apiKey.getBytes(StandardCharsets.UTF_8),
                    stored.getBytes(StandardCharsets.UTF_8));
        }
        return false;
    }
}
