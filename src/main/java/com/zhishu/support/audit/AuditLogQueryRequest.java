package com.zhishu.support.audit;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

public record AuditLogQueryRequest(
        Long actorId,
        String action,
        String targetType,
        Long targetId,
        OffsetDateTime timeFrom,
        OffsetDateTime timeTo,
        Integer page,
        Integer size
) {
    private static final Set<String> VALID_ACTIONS = Arrays.stream(AuditAction.values())
            .map(AuditAction::code)
            .collect(Collectors.toSet());

    private static final Set<String> VALID_TARGET_TYPES = Arrays.stream(AuditTargetType.values())
            .map(AuditTargetType::code)
            .collect(Collectors.toSet());

    static AuditLogQueryRequest parse(String actorId, String action, String targetType, String targetId,
                                      String timeFrom, String timeTo, String page, String size) {
        return new AuditLogQueryRequest(positiveId(actorId, "操作者"), action, targetType,
                positiveId(targetId, "目标"), parseTime(timeFrom, "开始时间"), parseTime(timeTo, "结束时间"),
                parseInteger(page, "页码"), parseInteger(size, "每页条数"));
    }

    public AuditLogQueryRequest {
        if (page != null && page < 1) {
            throw badRequest("页码必须大于或等于 1");
        }
        if (size != null && (size < 1 || size > 100)) {
            throw badRequest("每页条数必须为 1～100");
        }
        if (action != null && !VALID_ACTIONS.contains(action)) {
            throw badRequest("审计动作代码不存在");
        }
        if (targetType != null && !VALID_TARGET_TYPES.contains(targetType)) {
            throw badRequest("目标类型代码不存在");
        }
        if ((actorId != null && actorId < 1) || (targetId != null && targetId < 1)) {
            throw badRequest("操作者 ID 和目标 ID 必须为正整数");
        }
        if (timeFrom != null && timeTo != null && timeFrom.isAfter(timeTo)) {
            throw badRequest("开始时间不能晚于结束时间");
        }
    }

    private static Long positiveId(String raw, String label) {
        if (raw == null) {
            return null;
        }
        try {
            return Long.valueOf(raw);
        } catch (NumberFormatException invalid) {
            throw badRequest(label + " ID 必须为正整数");
        }
    }

    private static Integer parseInteger(String raw, String label) {
        if (raw == null) {
            return null;
        }
        try {
            return Integer.valueOf(raw);
        } catch (NumberFormatException invalid) {
            throw badRequest(label + "必须为整数");
        }
    }

    private static OffsetDateTime parseTime(String raw, String label) {
        if (raw == null) {
            return null;
        }
        try {
            var time = OffsetDateTime.parse(raw);
            // 限制到 PostgreSQL 可表达的常规业务年份。
            if (time.getYear() >= 1 && time.getYear() <= 9999) {
                return time;
            }
        } catch (DateTimeParseException invalid) {
            // 使用统一的中文错误，不返回原始查询内容。
        }
        throw badRequest(label + "必须为包含时区偏移的 ISO 8601 时间，年份范围为 0001～9999");
    }

    private static ResponseStatusException badRequest(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    public int pageOrDefault() {
        return page != null ? page : 1;
    }

    public int sizeOrDefault() {
        return size != null ? size : 20;
    }

    public long offset() {
        return (long) (pageOrDefault() - 1) * sizeOrDefault();
    }
}
