package com.zhishu.support.ticket.suggestion;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.knowledge.KnowledgeRetrievalService;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;

@Service
@EnableConfigurationProperties(TicketAiSuggestionProperties.class)
class TicketAiSuggestionService {
    private static final Logger log = LoggerFactory.getLogger(TicketAiSuggestionService.class);
    private static final int MAX_QUERY_CHARS = 4000;

    private final TicketAiSuggestionStore store;
    private final KnowledgeRetrievalService retrieval;
    private final KnowledgeEmbeddings embeddings;
    private final TicketAiChatClient chat;
    private final TicketAiSuggestionProperties config;

    TicketAiSuggestionService(TicketAiSuggestionStore store, KnowledgeRetrievalService retrieval,
                              KnowledgeEmbeddings embeddings, TicketAiChatClient chat,
                              TicketAiSuggestionProperties config) {
        this.store = store;
        this.retrieval = retrieval;
        this.embeddings = embeddings;
        this.chat = chat;
        this.config = config;
    }

    @Transactional(propagation = Propagation.NEVER)
    public TicketAiSuggestion generate(LoginUser user, long ticketId) {
        String query = buildQuery(store.prepare(user, ticketId));
        int topK = config.retrieval().topK();
        double threshold = config.retrieval().minScore();
        var citations = new ArrayList<TicketAiSuggestion.Citation>();
        for (var hit : retrieval.search(query, topK)) {
            if (!Double.isFinite(hit.score())) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "知识库检索返回无效分数");
            }
            if (hit.score() >= threshold) {
                citations.add(new TicketAiSuggestion.Citation(citations.size() + 1, hit.document().id(), hit.document().name(),
                        hit.chunkId(), hit.chunkIndex(), hit.headingPath(), hit.pageNumber(), hit.content(), hit.score()));
            }
        }
        var snapshots = List.copyOf(citations);
        boolean matched = !snapshots.isEmpty();
        String content = matched ? checkedDraft(chat.draft(query,
                snapshots.stream().map(TicketAiSuggestion.Citation::excerpt).toList())) : null;
        var result = matched ? TicketAiSuggestion.Result.GENERATED : TicketAiSuggestion.Result.NO_MATCH;
        try {
            return store.save(user, ticketId, new TicketAiSuggestionStore.NewSuggestion(query, content, embeddings.model(),
                    matched ? config.chat().model() : null, topK, threshold, result, snapshots));
        } catch (DataAccessException failure) {
            log.warn("写入工单 AI 建议失败: {}", failure.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "工单 AI 建议保存失败，请稍后重试");
        }
    }

    public TicketAiSuggestion.Page history(LoginUser user, long ticketId, int page, int size) {
        return store.history(user, ticketId, page, size);
    }

    private static String checkedDraft(String draft) {
        if (draft == null || draft.isBlank() || draft.length() > 8000 || draft.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "工单 AI 建议生成失败，请稍后重试");
        }
        return draft.strip();
    }

    private static String buildQuery(TicketAiSuggestionStore.QuerySource source) {
        var query = new StringBuilder("标题：").append(bounded(source.title(), 200))
                .append("\n描述：").append(bounded(source.description(), 2600));
        for (String supplement : source.latestSupplements().reversed()) {
            var excerpt = bounded(supplement, 360);
            if (!excerpt.isBlank()) {
                query.append("\n客户补充：").append(excerpt);
            }
        }
        return bounded(query.toString(), MAX_QUERY_CHARS);
    }

    private static String bounded(String text, int max) {
        String clean = text.replace('\0', ' ').strip();
        if (clean.length() <= max) {
            return clean;
        }
        return clean.substring(0, Character.isHighSurrogate(clean.charAt(max - 1)) ? max - 1 : max);
    }
}
