package com.zhishu.support.knowledge.document;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.common.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@Tag(name = "知识文档", description = "管理员上传和管理知识库文档")
@RequestMapping("/api/knowledge/documents")
@SecurityRequirement(name = OpenApiConfig.BEARER_SCHEME)
class KnowledgeDocumentController {

    private final KnowledgeDocumentService documents;

    KnowledgeDocumentController(KnowledgeDocumentService documents) {
        this.documents = documents;
    }

    @Operation(summary = "上传知识文档", description = "仅管理员可用；支持 PDF、TXT 和 Markdown，原文件内容重复时返回 409。")
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public KnowledgeDocumentService.UploadedDocument upload(@AuthenticationPrincipal LoginUser admin,
                                                              @RequestPart("file") MultipartFile file) {
        return documents.upload(admin, file);
    }

    @Operation(summary = "分页查询知识文档", description = "仅管理员可用；按创建时间倒序列出所有状态的文档。")
    @GetMapping
    public KnowledgeDocumentService.DocumentPage list(@AuthenticationPrincipal LoginUser admin,
                                                       @RequestParam(defaultValue = "1") int page,
                                                       @RequestParam(defaultValue = "20") int size) {
        return documents.list(admin, page, size);
    }

    @Operation(summary = "启用或停用知识文档", description = "仅管理员可用；停用后不参与检索，恢复启用需要已有可用片段。")
    @PutMapping("/{id}/status")
    public KnowledgeDocumentService.DocumentSummary setEnabled(@AuthenticationPrincipal LoginUser admin,
                                                                @PathVariable @Positive long id,
                                                                @Valid @RequestBody StatusRequest request) {
        return documents.setEnabled(admin, id, request.enabled());
    }

    @Operation(summary = "发布或撤回客户可见知识", description = "仅管理员可用。发布须传入审核时的 processingVersion，"
            + "且该版本仍为当前 READY 版本；撤回无需版本，不改变处理状态。")
    @PutMapping("/{id}/visibility")
    public KnowledgeDocumentService.DocumentSummary setVisibility(@AuthenticationPrincipal LoginUser admin,
                                                                    @PathVariable @Positive long id,
                                                                    @Valid @RequestBody VisibilityRequest request) {
        return documents.setVisibility(admin, id, request.published(), request.processingVersion());
    }

    @Operation(summary = "重新处理知识文档", description = "仅管理员可用；复用原文件重新解析和生成向量，已停用的文档不会自动启用。")
    @PostMapping("/{id}/reprocess")
    public KnowledgeDocumentService.UploadedDocument reprocess(@AuthenticationPrincipal LoginUser admin,
                                                                 @PathVariable @Positive long id) {
        return documents.reprocess(admin, id);
    }

    record VisibilityRequest(@NotNull(message = "必须指定 published（true 为发布，false 为撤回）") Boolean published,
                             @PositiveOrZero(message = "processingVersion 不能为负数") Long processingVersion) {
    }

    record StatusRequest(@NotNull(message = "必须指定 enabled（true 为启用，false 为停用）") Boolean enabled) {
    }
}
