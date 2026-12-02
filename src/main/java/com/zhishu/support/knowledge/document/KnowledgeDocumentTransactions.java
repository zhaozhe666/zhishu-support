package com.zhishu.support.knowledge.document;

import com.zhishu.support.audit.AuditAction;
import com.zhishu.support.audit.AuditService;
import com.zhishu.support.audit.AuditTargetType;
import com.zhishu.support.knowledge.KnowledgeFileType;
import com.zhishu.support.knowledge.ingest.KnowledgeImportService;
import com.zhishu.support.knowledge.persistence.KnowledgeChunkMapper;
import com.zhishu.support.knowledge.persistence.KnowledgeDocumentMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
class KnowledgeDocumentTransactions {

    private static final int INSERT_BATCH = 32;
    private final KnowledgeDocumentMapper documents;
    private final KnowledgeChunkMapper chunks;
    private final AuditService auditService;

    KnowledgeDocumentTransactions(KnowledgeDocumentMapper documents, KnowledgeChunkMapper chunks, AuditService auditService) {
        this.documents = documents;
        this.chunks = chunks;
        this.auditService = auditService;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Registration register(KnowledgeImportService.StagedDocument file, long uploaderId, String model) {
        var newDocument = new KnowledgeDocumentMapper.NewDocument(file.originalName(), file.type(),
                file.storageKey(), file.sizeBytes(), file.contentSha256());
        Long id = documents.insertProcessing(newDocument, uploaderId, model);
        if (id != null) {
            return new Registration(id, null, uploaderId);
        }
        // 并发冲突的记录可能不在 INSERT 的快照中；独立 SELECT 读取其已提交的状态。
        var existing = documents.findByContentSha256(file.contentSha256());
        if (existing == null) {
            throw new IllegalStateException("Conflicting knowledge document not found");
        }
        return new Registration(existing.id(), existing.status(), uploaderId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public KnowledgeDocumentService.DocumentPage list(int page, int size) {
        var total = documents.countDocuments();
        var items = documents.list(size, (page - 1L) * size).stream().map(KnowledgeDocumentService.DocumentSummary::from).toList();
        return new KnowledgeDocumentService.DocumentPage(items, page, size, total);
    }

    @Transactional
    public KnowledgeDocumentService.DocumentSummary setEnabled(long operatorId, long id, boolean enabled, String model) {
        var document = requireLocked(id);
        if (enabled) {
            if (!"READY".equals(document.status())) {
                if (!"DISABLED".equals(document.status()) || !model.equals(document.embeddingModel()) || !chunks.hasChunks(id)) {
                    throw problem(HttpStatus.CONFLICT, id, document.status(), "文档尚无可启用的处理结果，请先完成重新处理");
                }
                documents.enable(id);
            }
        } else if (!"DISABLED".equals(document.status())) {
            // 使已经领取任务的处理者失去写入资格，即使之后再次进入 PROCESSING。
            documents.disable(id);
            auditCustomerWithdrawal(operatorId, document, "DISABLE");
        }
        var saved = documents.summary(id);
        if (!document.status().equals(saved.status())) {
            auditService.logSuccessInTransaction(operatorId, AuditAction.CHANGE_DOCUMENT_STATUS, AuditTargetType.DOCUMENT,
                    id, Map.of("fromStatus", document.status(), "toStatus", saved.status()));
        }
        return KnowledgeDocumentService.DocumentSummary.from(saved);
    }

    @Transactional
    public KnowledgeDocumentService.DocumentSummary setVisibility(long operatorId, long id, boolean published,
                                                                  Long reviewedVersion) {
        var document = requireLocked(id);
        long currentVersion = document.processingVersion();
        Long nextVersion = null;
        if (published) {
            if (!"READY".equals(document.status())) {
                throw problem(HttpStatus.CONFLICT, id, document.status(), "只有处理完成（READY）的文档可以发布给客户");
            }
            if (!Objects.equals(reviewedVersion, currentVersion)) {
                var error = problem(HttpStatus.CONFLICT, id, document.status(), "文档处理版本已变更，请重新审核后发布");
                error.getBody().setProperty("processingVersion", currentVersion);
                throw error;
            }
            nextVersion = reviewedVersion;
        }
        if (!Objects.equals(document.customerPublishedVersion(), nextVersion)) {
            if (documents.setCustomerPublishedVersion(id, currentVersion, nextVersion) != 1) {
                throw new IllegalStateException("Locked document visibility update count mismatch");
            }
            auditVisibility(operatorId, id, currentVersion, published, "MANUAL");
        }
        return KnowledgeDocumentService.DocumentSummary.from(documents.summary(id));
    }

    @Transactional
    public ProcessingJob beginReprocess(long operatorId, long id) {
        var document = requireLocked(id);
        if ("PROCESSING".equals(document.status())) {
            throw problem(HttpStatus.CONFLICT, id, document.status(), "知识文档正在处理，不能重复发起");
        }
        documents.beginReprocess(id);
        auditCustomerWithdrawal(operatorId, document, "REPROCESS");
        return new ProcessingJob(id, document.processingVersion() + 1, "DISABLED".equals(document.status()),
                document.name(), document.fileType(), document.fileSize(), document.storageKey(), operatorId, true);
    }

    @Transactional
    public void complete(ProcessingJob job, String model, List<KnowledgeChunkMapper.NewChunk> prepared) {
        if (prepared.isEmpty()) {
            throw new IllegalStateException("No knowledge chunks to publish");
        }
        // 先确认本次任务仍有资格提交处理结果，再在同一事务中替换片段；不对客户发布。
        if (documents.publish(job.id(), job.version(), job.successStatus(), model) != 1) {
            throw superseded(job.id());
        }
        chunks.deleteForDocument(job.id());
        for (int i = 0; i < prepared.size(); i += INSERT_BATCH) {
            var batch = prepared.subList(i, Math.min(i + INSERT_BATCH, prepared.size()));
            if (chunks.insertBatch(job.id(), batch) != batch.size()) {
                throw new IllegalStateException("Knowledge chunk insert count mismatch");
            }
        }

        // 文档上传成功审计 - 在同一事务中记录
        auditService.logSuccessInTransaction(
                job.operatorId(),
                AuditAction.UPLOAD_DOCUMENT,
                AuditTargetType.DOCUMENT,
                job.id(),
                Map.of(
                        "fileType", job.type().name(),
                        "sizeBytes", job.sizeBytes(),
                        "chunkCount", prepared.size(),
                        "status", job.successStatus(),
                        "trigger", job.reprocess() ? "REPROCESS" : "UPLOAD"
                )
        );
    }

    @Transactional
    public void fail(ProcessingJob job, String error) {
        if (documents.markFailed(job.id(), job.version(), job.failureStatus(), error) != 1) {
            throw superseded(job.id());
        }
    }

    private void auditCustomerWithdrawal(long operatorId, KnowledgeDocumentMapper.LockedDocument document, String trigger) {
        if (document.customerPublishedVersion() != null) {
            auditVisibility(operatorId, document.id(), document.customerPublishedVersion(), false, trigger);
        }
    }

    private void auditVisibility(long operatorId, long id, long version, boolean published, String trigger) {
        auditService.logSuccessInTransaction(operatorId, AuditAction.CHANGE_DOCUMENT_VISIBILITY, AuditTargetType.DOCUMENT,
                id, Map.of("processingVersion", version, "published", published, "trigger", trigger));
    }

    private KnowledgeDocumentMapper.LockedDocument requireLocked(long id) {
        var document = documents.lock(id);
        if (document == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "知识文档不存在");
        }
        return document;
    }

    private SupersededProcessing superseded(long id) {
        var current = documents.findState(id);
        return new SupersededProcessing(id, current == null ? null : current.status());
    }

    static ResponseStatusException problem(HttpStatus code, long id, String currentStatus, String detail) {
        var error = new ResponseStatusException(code, detail);
        error.getBody().setProperty("documentId", id);
        if (currentStatus != null) {
            error.getBody().setProperty("documentStatus", currentStatus);
        }
        return error;
    }

    record Registration(long documentId, String existingStatus, long uploaderId) {
    }

    record ProcessingJob(long id, long version, boolean keepDisabled, String name, KnowledgeFileType type,
                         long sizeBytes, String storageKey, long operatorId, boolean reprocess) {
        String successStatus() {
            return keepDisabled ? "DISABLED" : "READY";
        }

        String failureStatus() {
            return keepDisabled ? "DISABLED" : "FAILED";
        }
    }

    static final class SupersededProcessing extends RuntimeException {
        private final long id;
        private final String status;

        SupersededProcessing(long id, String status) {
            this.id = id;
            this.status = status;
        }

        ResponseStatusException asProblem() {
            return problem(HttpStatus.CONFLICT, id, status, "本次处理已被后续管理操作取消，未发布片段");
        }
    }
}
