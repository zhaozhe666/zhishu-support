package com.zhishu.support.knowledge.persistence;

import com.zhishu.support.knowledge.KnowledgeFileType;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

@Mapper
public interface KnowledgeDocumentMapper {

    String SUMMARY = """
            id, name, file_type, file_size, status, uploader_id, embedding_model, error_message, created_at, updated_at
            """;

    @Select(value = """
            INSERT INTO knowledge_document (name, file_type, storage_key, file_size, status, uploader_id, embedding_model, content_sha256)
            VALUES (#{file.originalName}, #{file.type}, #{file.storageKey}, #{file.sizeBytes},
                    'PROCESSING', #{uploaderId}, #{model}, #{file.contentSha256})
            ON CONFLICT ON CONSTRAINT uk_knowledge_document_content_sha256 DO NOTHING
            RETURNING id
            """, affectData = true)
    Long insertProcessing(@Param("file") NewDocument file,
                          @Param("uploaderId") long uploaderId, @Param("model") String model);

    @Select("SELECT id, status FROM knowledge_document WHERE content_sha256 = #{contentSha256}")
    ExistingDocument findByContentSha256(String contentSha256);

    @Select("SELECT id, status FROM knowledge_document WHERE id = #{id}")
    ExistingDocument findState(long id);

    @Select("SELECT " + SUMMARY + " FROM knowledge_document ORDER BY created_at DESC, id DESC LIMIT #{limit} OFFSET #{offset}")
    List<Summary> list(@Param("limit") int limit, @Param("offset") long offset);

    @Select("SELECT count(*) FROM knowledge_document")
    long countDocuments();

    @Select("SELECT " + SUMMARY + " FROM knowledge_document WHERE id = #{id}")
    Summary summary(long id);

    @Select("""
            SELECT id, name, file_type, file_size, status, storage_key, embedding_model, processing_version, uploader_id
            FROM knowledge_document WHERE id = #{id} FOR UPDATE
            """)
    LockedDocument lock(long id);

    @Update("""
            UPDATE knowledge_document SET status = 'PROCESSING', processing_version = processing_version + 1,
                   error_message = NULL, updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    void beginReprocess(long id);

    @Update("""
            UPDATE knowledge_document SET status = 'DISABLED', processing_version = processing_version + 1,
                   updated_at = CURRENT_TIMESTAMP WHERE id = #{id}
            """)
    void disable(long id);

    @Update("""
            UPDATE knowledge_document SET status = 'READY', error_message = NULL, updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    void enable(long id);

    @Update("""
            UPDATE knowledge_document SET status = #{status}, embedding_model = #{model}, error_message = NULL,
                   updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id} AND status = 'PROCESSING' AND processing_version = #{version}
            """)
    int publish(@Param("id") long id, @Param("version") long version, @Param("status") String status, @Param("model") String model);

    @Update("""
            UPDATE knowledge_document SET status = #{status}, error_message = #{message}, updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id} AND status = 'PROCESSING' AND processing_version = #{version}
            """)
    int markFailed(@Param("id") long id, @Param("version") long version, @Param("status") String status, @Param("message") String message);

    record NewDocument(String originalName, KnowledgeFileType type, String storageKey, long sizeBytes,
                       String contentSha256) {
    }

    record ExistingDocument(long id, String status) {
    }

    record Summary(long id, String name, KnowledgeFileType fileType, long fileSize, String status, long uploaderId,
                   String embeddingModel, String errorMessage, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    record LockedDocument(long id, String name, KnowledgeFileType fileType, long fileSize, String status, String storageKey,
                          String embeddingModel, long processingVersion, long uploaderId) {
    }
}
