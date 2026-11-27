package com.github.nekolr.peashooter.api.sonarr.response;

import java.util.List;

/**
 * Sonarr 通知渠道响应（轻量结构，避免反序列化其他通知插件的 selectOptions 时因 value 类型不匹配而失败）
 */
public record Notification(
        Integer id,
        String implementationName,
        String implementation,
        String name,
        List<Field> fields
) {

    public record Field(String name, Object value) {
    }
}
