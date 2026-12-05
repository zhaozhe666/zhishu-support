package com.zhishu.support.auth.service;

import com.zhishu.support.auth.config.AuthSessionCleanupProperties;
import com.zhishu.support.auth.persistence.AuthSessionCleanupMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** One bounded transaction per invocation; a busy owner or session is left for a later scan. */
@Service
@EnableConfigurationProperties(AuthSessionCleanupProperties.class)
public class AuthSessionCleanupService {
    private final AuthSessionCleanupMapper mapper;
    private final AuthSessionCleanupProperties properties;

    public AuthSessionCleanupService(AuthSessionCleanupMapper mapper, AuthSessionCleanupProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int cleanBatch() {
        var cutoff = mapper.retentionCutoff();
        var candidates = mapper.candidates(cutoff, properties.batchSize());
        int deleted = 0;
        for (var candidate : candidates) {
            if (mapper.lockOwner(candidate.userId()) == null) continue;
            if (mapper.lockRetainedOutSession(candidate.id(), candidate.userId(), cutoff) == null) continue;
            deleted += mapper.deleteWholeChain(candidate.id(), candidate.userId(), cutoff);
        }
        return deleted;
    }
}
