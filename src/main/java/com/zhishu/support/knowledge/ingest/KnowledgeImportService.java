package com.zhishu.support.knowledge.ingest;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.knowledge.KnowledgeFileType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;

@Service
@EnableConfigurationProperties(KnowledgeImportProperties.class)
public class KnowledgeImportService {

    private final UploadValidator validator;
    private final KnowledgeFileStorage storage;
    private final TikaTextExtractor extractor;
    private final DocumentChunker chunker;

    KnowledgeImportService(UploadValidator validator, KnowledgeFileStorage storage,
                                  TikaTextExtractor extractor, DocumentChunker chunker) {
        this.validator = validator;
        this.storage = storage;
        this.extractor = extractor;
        this.chunker = chunker;
    }

    PreparedDocument prepare(LoginUser user, MultipartFile upload) {
        var saved = stage(user, upload);
        try {
            return new PreparedDocument(saved.originalName(), saved.type(), saved.storageKey(), saved.sizeBytes(),
                    extractChunks(saved));
        } catch (RuntimeException failure) {
            discard(saved.storageKey());
            throw failure;
        }
    }

    // 请求级校验失败不建数据库记录；通过后把文件所有权交给调用方。
    public StagedDocument stage(LoginUser user, MultipartFile upload) {
        requireAdmin(user);
        if (upload == null) {
            throw UploadValidator.emptyUpload();
        }
        var spec = validator.validateMetadata(upload.getOriginalFilename(), upload.getSize());
        KnowledgeFileStorage.StoredFile saved = null;
        try {
            try (var source = upload.getInputStream()) {
                saved = storage.save(source, spec.type());
            }
            validator.validateContent(storage.file(saved.key()), spec.type());
            return new StagedDocument(spec.originalName(), spec.type(), saved.key(), saved.sizeBytes(), saved.contentSha256());
        } catch (IOException | RuntimeException failure) {
            if (saved != null) {
                discard(saved.key());
            }
            if (failure instanceof ResponseStatusException statusException) {
                throw statusException;
            }
            throw storageFailure();
        }
    }

    private List<Chunk> extractChunks(StagedDocument saved) {
        return extractChunks(saved.storageKey(), saved.type());
    }

    public List<Chunk> extractChunks(String storageKey, KnowledgeFileType type) {
        try {
            return chunker.split(extractor.extract(storage.file(storageKey), type), type);
        } catch (IOException e) {
            throw storageFailure();
        }
    }

    public void discard(String storageKey) {
        try {
            storage.delete(storageKey);
        } catch (IOException e) {
            throw storageFailure();
        }
    }

    public static void requireAdmin(LoginUser user) {
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未认证");
        }
        if (!user.roles().contains("ADMIN")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可管理知识文档");
        }
    }

    private static ResponseStatusException storageFailure() {
        return new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "知识文档导入失败，请联系管理员");
    }

    public record StagedDocument(String originalName, KnowledgeFileType type, String storageKey, long sizeBytes, String contentSha256) {
    }

    public record Chunk(int index, String content, List<String> headingPath, Integer pageNumber) {
        public Chunk {
            headingPath = List.copyOf(headingPath);
        }
    }

    record PreparedDocument(String originalName, KnowledgeFileType type, String storageKey,
                            long sizeBytes, List<Chunk> chunks) {
        PreparedDocument {
            chunks = List.copyOf(chunks);
        }
    }
}
