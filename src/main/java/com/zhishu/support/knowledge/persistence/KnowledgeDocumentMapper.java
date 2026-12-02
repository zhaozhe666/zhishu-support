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
            id, name, file_type, file_size, status, uploader_id, embedding_model, error_message, created_at, updated_at,
            processing_version, customer_published_version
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

    @Select("""
            <script>
            SELECT id AS document_id, processing_version FROM knowledge_document
            WHERE status = 'READY' AND embedding_model = #{model}
              AND customer_published_version IS NOT NULL AND customer_published_version = processing_version
              AND id IN
              <foreach collection="documentIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<VisibleVersion> findCustomerVisibleVersions(@Param("documentIds") List<Long> documentIds, @Param("model") String model);

    record VisibleVersion(long documentId, long processingVersion) {
    }

    @Select("SELECT " + SUMMARY + " FROM knowledge_document WHERE id = #{id}")
    Summary summary(long id);

    @Select("""
            SELECT id, name, file_type, file_size, status, storage_key, embedding_model, processing_version, uploader_id,
                   customer_published_version
            FROM knowledge_document WHERE id = #{id} FOR UPDATE
            """)
    LockedDocument lock(long id);

    @Update("""
            UPDATE knowledge_document SET status = 'PROCESSING', processing_version = processing_version + 1,
                   customer_published_version = NULL, error_message = NULL, updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    void beginReprocess(long id);

    @Update("""
            UPDATE knowledge_document SET status = 'DISABLED', processing_version = processing_version + 1,
                   customer_published_version = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = #{id}
            """)
    void disable(long id);

    @Update("""
            UPDATE knowledge_document SET status = 'READY', error_message = NULL, updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    void enable(long id);

    @Update("""
            UPDATE knowledge_document SET customer_published_version = #{publishedVersion,jdbcType=BIGINT},
                   updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id} AND processing_version = #{currentVersion}
            """)
    int setCustomerPublishedVersion(@Param("id") long id, @Param("currentVersion") long currentVersion,
                                    @Param("publishedVersion") Long publishedVersion);

    // 提交处理结果，不改变客户可见性。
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
                   String embeddingModel, String errorMessage, OffsetDateTime createdAt, OffsetDateTime updatedAt,
                   long processingVersion, Long customerPublishedVersion) {
    }

    record LockedDocument(long id, String name, KnowledgeFileType fileType, long fileSize, String status, String storageKey,
                          String embeddingModel, long processingVersion, long uploaderId, Long customerPublishedVersion) {
    }
}
