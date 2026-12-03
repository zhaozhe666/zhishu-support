package com.zhishu.support.knowledge.document;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.knowledge.KnowledgeFileType;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddings;
import com.zhishu.support.knowledge.ingest.KnowledgeImportService;
import com.zhishu.support.knowledge.persistence.KnowledgeChunkMapper;
import com.zhishu.support.knowledge.persistence.KnowledgeDocumentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

@Service
public class KnowledgeDocumentService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeDocumentService.class);
    private static final int MAX_EMBEDDING_HEADING = 256; // Unicode 码点；只限制向量输入，不截断引用元数据。
    private static final String STORAGE_ERROR = "知识文档保存失败，请稍后重试";
    private final KnowledgeImportService importer;
    private final KnowledgeEmbeddings embeddings;
    private final KnowledgeDocumentTransactions transactions;
    private final ObjectMapper json;

    KnowledgeDocumentService(KnowledgeImportService importer, KnowledgeEmbeddings embeddings,
                             KnowledgeDocumentTransactions transactions, ObjectMapper json) {
        this.importer = importer;
        this.embeddings = embeddings;
        this.transactions = transactions;
        this.json = json;
    }

    // 拒绝从已有事务中调用，确保文件处理和模型调用不占用导入写事务。
    @Transactional(propagation = Propagation.NEVER)
    public UploadedDocument upload(LoginUser admin, MultipartFile multipart) {
        var file = importer.stage(admin, multipart);
        KnowledgeDocumentTransactions.Registration registration;
        try {
            registration = transactions.register(file, admin.userId(), embeddings.model());
        } catch (RuntimeException failure) {
            importer.discard(file.storageKey());
            log.warn("未能建立知识文档记录: {}", failure.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, STORAGE_ERROR);
        }

        if (registration.existingStatus() != null) {
            importer.discard(file.storageKey());
            throw duplicate(registration);
        }
        // V8 为新登记的上传初始化第 0 版；停用会取消旧任务提交处理结果的资格。
        return process(new KnowledgeDocumentTransactions.ProcessingJob(registration.documentId(), 0, false,
                file.originalName(), file.type(), file.sizeBytes(), file.storageKey(), registration.uploaderId(), false));
    }

    public DocumentPage list(LoginUser admin, int page, int size) {
        KnowledgeImportService.requireAdmin(admin);
        if (page < 1 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "页码须大于 0，每页条数必须为 1～100");
        }
        return transactions.list(page, size);
    }

    public DocumentSummary setEnabled(LoginUser admin, long id, boolean enabled) {
        KnowledgeImportService.requireAdmin(admin);
        return transactions.setEnabled(admin.userId(), id, enabled, embeddings.model());
    }

    public DocumentSummary setVisibility(LoginUser admin, long id, boolean published, Long reviewedVersion) {
        KnowledgeImportService.requireAdmin(admin);
        if (published && reviewedVersion == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "发布时必须指定审核通过的 processingVersion");
        }
        return transactions.setVisibility(admin.userId(), id, published, reviewedVersion);
    }

    @Transactional(propagation = Propagation.NEVER)
    public UploadedDocument reprocess(LoginUser admin, long id) {
        KnowledgeImportService.requireAdmin(admin);
        return process(transactions.beginReprocess(admin.userId(), id));
    }

    private UploadedDocument process(KnowledgeDocumentTransactions.ProcessingJob job) {
        List<KnowledgeImportService.Chunk> chunks;
        try {
            chunks = importer.extractChunks(job.storageKey(), job.type());
        } catch (RuntimeException failure) {
            if (failure instanceof ResponseStatusException status && status.getStatusCode().value() == 422) {
                // 此包解析/分片的 422 原因均为固定提示，不包含文件名、正文或第三方异常。
                throw failed(job, HttpStatus.UNPROCESSABLE_CONTENT, status.getReason());
            }
            throw failed(job, HttpStatus.INTERNAL_SERVER_ERROR, "知识文档处理失败，请联系管理员");
        }

        List<String> vectors;
        try {
            vectors = embeddings.documentVectors(chunks.stream().map(KnowledgeDocumentService::embeddingText).toList());
        } catch (RuntimeException failure) {
            if (failure instanceof ResponseStatusException status) {
                if (status.getStatusCode().value() == 504) {
                    throw failed(job, HttpStatus.GATEWAY_TIMEOUT, KnowledgeEmbeddings.documentTimedOut().getReason());
                }
                if (status.getStatusCode().value() == 503) {
                    throw failed(job, HttpStatus.SERVICE_UNAVAILABLE, KnowledgeEmbeddings.unavailable().getReason());
                }
            }
            throw failed(job, HttpStatus.BAD_GATEWAY, KnowledgeEmbeddings.badResponse().getReason());
        }

        try {
            var rows = new ArrayList<KnowledgeChunkMapper.NewChunk>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                var chunk = chunks.get(i);
                rows.add(new KnowledgeChunkMapper.NewChunk(chunk.index(), chunk.content(), json.writeValueAsString(chunk.headingPath()),
                        chunk.pageNumber(), vectors.get(i)));
            }
            transactions.complete(job, embeddings.model(), rows);
        } catch (KnowledgeDocumentTransactions.SupersededProcessing superseded) {
            throw superseded.asProblem();
        } catch (RuntimeException failure) {
            // complete 的事务已回滚；失败记录使用新事务，不把 SQL 原文或绑定参数写入响应。
            log.warn("写入知识文档 {} 的片段失败: {}", job.id(), failure.getClass().getSimpleName());
            throw failed(job, HttpStatus.INTERNAL_SERVER_ERROR, STORAGE_ERROR);
        }
        return new UploadedDocument(job.id(), job.name(), job.type(), job.sizeBytes(), job.successStatus(), chunks.size());
    }

    private static String embeddingText(KnowledgeImportService.Chunk chunk) {
        if (chunk.headingPath().isEmpty()) {
            return chunk.content();
        }
        // 优先保留最贴近正文的标题；避免超长标题随每个片段重复发送。
        var path = chunk.headingPath();
        var heading = new StringBuilder();
        int remaining = MAX_EMBEDDING_HEADING;
        for (int i = path.size() - 1; i >= 0; i--) {
            int separator = heading.isEmpty() ? 0 : 3;
            int capacity = remaining - separator;
            if (capacity <= 0) {
                break;
            }
            var title = path.get(i);
            int length = title.codePointCount(0, title.length());
            if (length > capacity && separator != 0) {
                break;
            }
            int take = Math.min(length, capacity);
            if (separator != 0) {
                heading.insert(0, " / ");
            }
            heading.insert(0, title.substring(0, title.offsetByCodePoints(0, take)));
            remaining -= take + separator;
        }
        return heading + "\n\n" + chunk.content();
    }

    private static ResponseStatusException duplicate(KnowledgeDocumentTransactions.Registration registration) {
        String detail = switch (registration.existingStatus()) {
            case "PROCESSING" -> "相同内容的知识文档正在处理，请等待现有文档完成";
            case "FAILED" -> "相同内容的知识文档已存在但处理失败，请重新处理原文档";
            case "DISABLED" -> "相同内容的知识文档已停用，请在文档列表管理原文档";
            default -> "相同内容的知识文档已存在，请使用已有文档";
        };
        return KnowledgeDocumentTransactions.problem(HttpStatus.CONFLICT, registration.documentId(), registration.existingStatus(), detail);
    }

    private ResponseStatusException failed(KnowledgeDocumentTransactions.ProcessingJob job, HttpStatus status, String reason) {
        try {
            transactions.fail(job, reason);
            return KnowledgeDocumentTransactions.problem(status, job.id(), job.failureStatus(), reason);
        } catch (KnowledgeDocumentTransactions.SupersededProcessing superseded) {
            return superseded.asProblem();
        } catch (RuntimeException failure) {
            log.warn("未能记录知识文档 {} 的失败状态: {}", job.id(), failure.getClass().getSimpleName());
            return KnowledgeDocumentTransactions.problem(HttpStatus.INTERNAL_SERVER_ERROR, job.id(), null,
                    "无法确认知识文档状态，请联系管理员");
        }
    }

    public record UploadedDocument(long id, String name, KnowledgeFileType fileType,
                                   long fileSize, String status, int chunkCount) {
    }

    public record DocumentSummary(long id, String name, KnowledgeFileType fileType, long fileSize, String status,
                                  long uploaderId, String embeddingModel, String errorMessage,
                                  OffsetDateTime createdAt, OffsetDateTime updatedAt,
                                  long processingVersion, Long customerPublishedVersion) {
        static DocumentSummary from(KnowledgeDocumentMapper.Summary row) {
            return new DocumentSummary(row.id(), row.name(), row.fileType(), row.fileSize(), row.status(), row.uploaderId(),
                    row.embeddingModel(), row.errorMessage(), row.createdAt(), row.updatedAt(),
                    row.processingVersion(), row.customerPublishedVersion());
        }
    }

    public record DocumentPage(List<DocumentSummary> items, int page, int size, long total) {
        public DocumentPage {
            items = List.copyOf(items);
        }
    }
}
