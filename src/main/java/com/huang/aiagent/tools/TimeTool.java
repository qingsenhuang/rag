package com.huang.aiagent.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/**
 * 时间工具：获取当前日期时间、时区、时间戳，以及计算日期间隔
 */
@Component
public class TimeTool {

    /**
     * 默认时区
     */
    private static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter DATE_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss EEEE", Locale.CHINA);

    private static final DateTimeFormatter DATE_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /**
     * 获取指定时区的当前日期、时间、星期和时间戳
     *
     * @param timeZone IANA 时区，如 Asia/Shanghai、UTC；留空默认 Asia/Shanghai
     */
    @Tool(description = "Get the current date, time, weekday and epoch timestamp for a given IANA time zone (leave empty to use Asia/Shanghai)")
    public String getCurrentDateTime(
            @ToolParam(description = "IANA time zone id, e.g. Asia/Shanghai, UTC. Leave empty to use Asia/Shanghai", required = false) String timeZone) {
        try {
            ZoneId zoneId = (timeZone == null || timeZone.isBlank())
                    ? DEFAULT_ZONE
                    : ZoneId.of(timeZone.trim());
            ZonedDateTime now = ZonedDateTime.now(zoneId);
            return String.format("当前时间：%s，时区：%s，时间戳(毫秒)：%d",
                    now.format(DATE_TIME_FORMATTER), zoneId.getId(), now.toInstant().toEpochMilli());
        } catch (DateTimeException e) {
            return "获取时间失败：无效的时区 " + timeZone + "，请使用如 Asia/Shanghai、UTC 这样的 IANA 时区格式";
        }
    }

    /**
     * 计算两个日期相差的天数，可用于恋爱纪念日等场景
     *
     * @param startDate 开始日期，格式 yyyy-MM-dd
     * @param endDate   结束日期，格式 yyyy-MM-dd；留空默认今天
     */
    @Tool(description = "Calculate the number of days between two dates in yyyy-MM-dd format; leave endDate empty to use today")
    public String calculateDaysBetween(
            @ToolParam(description = "Start date in yyyy-MM-dd format") String startDate,
            @ToolParam(description = "End date in yyyy-MM-dd format, leave empty to use today", required = false) String endDate) {
        try {
            LocalDate start = LocalDate.parse(startDate.trim(), DATE_FORMATTER);
            LocalDate end = (endDate == null || endDate.isBlank())
                    ? LocalDate.now(DEFAULT_ZONE)
                    : LocalDate.parse(endDate.trim(), DATE_FORMATTER);
            long days = ChronoUnit.DAYS.between(start, end);
            return String.format("从 %s 到 %s 相差 %d 天（含起始日共 %d 天）",
                    start, end, days, Math.abs(days) + 1);
        } catch (Exception e) {
            return "日期计算失败：请使用 yyyy-MM-dd 格式，如 2024-01-01";
        }
    }
}
