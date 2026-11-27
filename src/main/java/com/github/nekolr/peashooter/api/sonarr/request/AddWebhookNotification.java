package com.github.nekolr.peashooter.api.sonarr.request;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class AddWebhookNotification {

    /**
     * 通知 id，更新已有通知（PUT）时使用，新建时为 null（必须省略，避免 Sonarr 反序列化 int 报错）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer id;
    private String name;
    private List<NotificationField> fields;
    private Boolean onGrab;
    private String implementationName;
    private String implementation;
    private String configContract;
}
