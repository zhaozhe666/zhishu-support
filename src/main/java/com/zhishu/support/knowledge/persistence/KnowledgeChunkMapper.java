package com.zhishu.support.knowledge.persistence;

import com.zhishu.support.knowledge.KnowledgeFileType;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.List;

@Mapper
public interface KnowledgeChunkMapper {

    @Select("SELECT EXISTS (SELECT 1 FROM knowledge_chunk WHERE document_id = #{documentId})")
    boolean hasChunks(long documentId);

    @Delete("DELETE FROM knowledge_chunk WHERE document_id = #{documentId}")
    void deleteForDocument(long documentId);

    @Insert("""
            <script>
            INSERT INTO knowledge_chunk (document_id, chunk_index, content, heading_path, page_number, embedding)
            VALUES
            <foreach collection="rows" item="row" separator=",">
              (#{documentId}, #{row.index}, #{row.content}, CAST(#{row.headingJson} AS jsonb),
               #{row.pageNumber,jdbcType=INTEGER}, CAST(#{row.vector} AS vector))
            </foreach>
            </script>
            """)
    int insertBatch(@Param("documentId") long documentId, @Param("rows") List<NewChunk> rows);

    @Select("""
            SELECT c.id AS chunk_id, d.id AS document_id, d.name AS document_name, d.file_type,
                   d.file_size, d.created_at AS document_created_at, c.chunk_index, c.content,
                   CAST(c.heading_path AS text) AS heading_json, c.page_number,
                   1.0 - (c.embedding <=> CAST(#{vector} AS vector)) AS score
            FROM knowledge_chunk c
            JOIN knowledge_document d ON d.id = c.document_id
            WHERE d.status = 'READY' AND d.embedding_model = #{model}
            ORDER BY (c.embedding <=> CAST(#{vector} AS vector)), c.id
            LIMIT #{limit}
            """)
    List<HitRow> search(@Param("vector") String vector, @Param("model") String model, @Param("limit") int limit);

    @Select("""
            SELECT d.id AS document_id, d.processing_version, d.name AS document_name, c.content,
                   CAST(c.heading_path AS text) AS heading_json, c.page_number,
                   1.0 - (c.embedding <=> CAST(#{vector} AS vector)) AS score
            FROM knowledge_chunk c
            JOIN knowledge_document d ON d.id = c.document_id
            WHERE d.status = 'READY'
              AND d.embedding_model = #{model}
              AND d.customer_published_version IS NOT NULL
              AND d.customer_published_version = d.processing_version
            ORDER BY (c.embedding <=> CAST(#{vector} AS vector)), c.id
            LIMIT #{limit}
            """)
    List<CustomerHitRow> searchForCustomer(@Param("vector") String vector, @Param("model") String model,
                                           @Param("limit") int limit);

    record CustomerHitRow(long documentId, long processingVersion, String documentName, String content,
                          String headingJson, Integer pageNumber, double score) {
    }

    record NewChunk(int index, String content, String headingJson, Integer pageNumber, String vector) {
    }

    record HitRow(long chunkId, long documentId, String documentName, KnowledgeFileType fileType,
                  long fileSize, OffsetDateTime documentCreatedAt, int chunkIndex, String content,
                  String headingJson, Integer pageNumber, double score) {
    }
}
