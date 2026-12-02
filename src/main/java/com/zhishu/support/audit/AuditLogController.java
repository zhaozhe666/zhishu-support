package com.zhishu.support.audit;

import com.zhishu.support.common.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;

@RestController
@Tag(name = "审计日志", description = "管理员查询系统操作审计记录")
@RequestMapping("/api/audit-logs")
@SecurityRequirement(name = OpenApiConfig.BEARER_SCHEME)
public class AuditLogController {

    private final AuditService auditService;

    public AuditLogController(AuditService auditService) {
        this.auditService = auditService;
    }

    @Operation(
            summary = "查询审计日志",
            description = """
                    仅管理员可用。所有筛选条件按 AND 组合，ID 必须为正整数。
                    时间必须包含时区偏移（如 2026-12-01T00:00:00Z），起止边界均包含，允许只传一端或两端相等。
                    按发生时间和 ID 倒序。页码从 1 开始，默认第 1 页，每页默认 20 条、允许 1～100 条。
                    """
    )
    @GetMapping
    public AuditLogResponse query(
            @RequestParam(required = false) String actorId,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String targetId,
            @RequestParam(required = false) String timeFrom,
            @RequestParam(required = false) String timeTo,
            @RequestParam(required = false) String page,
            @RequestParam(required = false) String size
    ) {
        return auditService.query(AuditLogQueryRequest.parse(actorId, action, targetType, targetId,
                timeFrom, timeTo, page, size));
    }
}
