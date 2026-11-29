package com.zhishu.support.knowledge;

import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddings;
import com.zhishu.support.knowledge.persistence.KnowledgeChunkMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;

@Service
public class KnowledgeRetrievalService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeRetrievalService.class);
    private static final TypeReference<List<String>> HEADING_PATH = new TypeReference<>() {};
    private final KnowledgeEmbeddings embeddings;
    private final KnowledgeChunkMapper chunks;
    private final ObjectMapper json;

    KnowledgeRetrievalService(KnowledgeEmbeddings embeddings, KnowledgeChunkMapper chunks, ObjectMapper json) {
        this.embeddings = embeddings;
        this.chunks = chunks;
        this.json = json;
    }

    /** 供第 5 周服务调用；调用者先处理工单权限。本方法不应用相关度阈值。 */
    @Transactional(propagation = Propagation.NEVER)
    public List<Hit> search(String question, int topK) {
        if (question == null || question.isBlank() || question.length() > 10000 || question.indexOf('\0') >= 0
                || topK < 1 || topK > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "检索问题不能为空或超过 10000 字符，TopK 必须为 1～50");
        }
        String vector = embeddings.queryVector(question);
        try {
            return chunks.search(vector, embeddings.model(), topK).stream().map(row -> new Hit(row.chunkId(), row.chunkIndex(),
                    row.content(), row.score(), new DocumentMetadata(row.documentId(), row.documentName(), row.fileType(),
                    row.fileSize(), row.documentCreatedAt()), json.readValue(row.headingJson(), HEADING_PATH), row.pageNumber())).toList();
        } catch (RuntimeException e) {
            log.warn("知识库检索失败: {}", e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "知识库检索失败，请稍后重试");
        }
    }

    public record Hit(long chunkId, int chunkIndex, String content, double score, DocumentMetadata document,
                      List<String> headingPath, Integer pageNumber) {
        public Hit {
            headingPath = List.copyOf(headingPath);
        }
    }

    public record DocumentMetadata(long id, String name, KnowledgeFileType fileType, long fileSize, OffsetDateTime createdAt) {
    }
}
