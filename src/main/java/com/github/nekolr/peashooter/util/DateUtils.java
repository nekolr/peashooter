package com.github.nekolr.peashooter.util;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Date;

public class DateUtils {

    /**
     * 解析日期时间字符串：若自带时区偏移（如 +08:00 / Z）则保留其偏移量，否则按系统默认时区解释
     */
    public static Date parse(String datetime, DateTimeFormatter dateTimeFormatter) {
        try {
            Instant instant = OffsetDateTime.parse(datetime, dateTimeFormatter).toInstant();
            return Date.from(instant);
        } catch (DateTimeParseException ignored) {
            LocalDateTime l = LocalDateTime.parse(datetime, dateTimeFormatter);
            return Date.from(l.atZone(ZoneId.systemDefault()).toInstant());
        }
    }

}
