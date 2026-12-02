package com.zhishu.support.assistant;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CustomerConversationStoreTests {
    private static final long HOUR = Duration.ofHours(1).toNanos();
    private final AtomicLong time = new AtomicLong();
    private final CaffeineCustomerConversationStore store = store(2, 4, 4000);

    @Test
    void renewsAtAdmissionEvenForSubsecondWritesButNotOnCompletionOrAccess() {
        var first = store.begin(1, null, () -> () -> {});
        store.complete(first, "怎么重置密码？");
        long acceptedAt = Duration.ofMillis(100).toNanos();
        time.set(acceptedAt);
        var second = store.begin(1, first.id(), () -> () -> {});
        assertThat(second.history()).containsExactly("怎么重置密码？");

        time.set(HOUR);
        // 已经超过第一条的截止时间，第二条受理后的截止时间还没到。
        assertStatus(HttpStatus.CONFLICT, () -> store.begin(1, first.id(), () -> { throw new AssertionError(); }));
        time.set(acceptedAt + HOUR - 1);
        store.complete(second, "那要等多久？");
        time.incrementAndGet();
        assertStatus(HttpStatus.NOT_FOUND, () -> store.end(1, first.id()));
    }

    @Test
    void rejectedAdmissionDoesNotRenewOrReplaceAnExistingConversation() {
        var first = store.begin(1, null, () -> () -> {});
        store.complete(first, "主题");
        time.set(HOUR - 1);
        assertStatus(HttpStatus.NOT_FOUND, () -> store.begin(2, first.id(), () -> { throw new AssertionError(); }));
        assertStatus(HttpStatus.TOO_MANY_REQUESTS, () -> store.begin(1, first.id(), () -> {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }));
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE, () -> store.begin(1, null, () -> {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }));
        // 旧 ID 到截止前仍是活动会话（会话存在才能到达准入）。
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE, () -> store.begin(1, first.id(), () -> {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }));
        time.incrementAndGet();
        assertStatus(HttpStatus.NOT_FOUND, () -> store.begin(1, first.id(), () -> { throw new AssertionError(); }));
    }

    @Test
    void fullCachePreservesOtherAccountsAndImmediatelyReusesExpiredAndClosedCapacity() {
        var alice = store.begin(1, null, () -> () -> {});
        store.complete(alice, "甲");
        time.set(1);
        var bob = store.begin(2, null, () -> () -> {});
        store.complete(bob, "乙");
        time.set(HOUR - 1);
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE, () -> store.begin(3, null, () -> { throw new AssertionError(); }));
        var continued = store.begin(2, bob.id(), () -> () -> {});
        assertThat(continued.history()).containsExactly("乙");
        store.complete(continued, "续");
        store.cleanUp();
        time.incrementAndGet();
        var carol = store.begin(3, null, () -> () -> {});
        assertStatus(HttpStatus.NOT_FOUND, () -> store.end(1, alice.id()));
        store.end(3, carol.id());
        var replacement = store.begin(2, null, () -> () -> {});
        assertThat(replacement.id()).isNotEqualTo(bob.id());
        assertThat(replacement.history()).isEmpty();
        assertStatus(HttpStatus.NOT_FOUND, () -> store.end(2, bob.id()));
        assertThat(store.begin(4, null, () -> () -> {}).history()).isEmpty();
    }

    @Test
    void evictsOldestMessagesByCountAndUtf16Length() {
        // 补充平面字符占两个 UTF-16 代码单元。
        var bounded = store(1, 4, 8);
        var turn = bounded.begin(1, null, () -> () -> {});
        UUID id = turn.id();
        for (String text : new String[]{"甲", "乙", "甲", "乙", "丙"}) {
            bounded.complete(turn, text);
            turn = bounded.begin(1, id, () -> () -> {});
        }
        assertThat(turn.history()).containsExactly("乙", "甲", "乙", "丙");
        bounded.complete(turn, "🧩🧩🧩");
        turn = bounded.begin(1, id, () -> () -> {});
        assertThat(turn.history()).containsExactly("乙", "丙", "🧩🧩🧩");
        bounded.complete(turn, "字".repeat(9));
        assertThat(bounded.begin(1, id, () -> () -> {}).history()).isEmpty();
    }

    @Test
    void failedOpeningReleasesCapacityAndFailedFollowUpRetainsOnlyCompletedHistory() {
        var single = store(1, 4, 4000);
        var failed = single.begin(1, null, () -> () -> {});
        single.fail(failed);
        assertStatus(HttpStatus.NOT_FOUND, () -> single.end(1, failed.id()));
        var first = single.begin(2, null, () -> () -> {});
        single.complete(first, "主题");
        time.set(HOUR - 1);
        var second = single.begin(2, first.id(), () -> () -> {});
        single.fail(second);
        time.set(HOUR);
        assertThat(single.begin(2, first.id(), () -> () -> {}).history()).containsExactly("主题");
    }

    @Test
    void expiredPendingTurnCannotFinishOrInvalidateReplacement() {
        var pending = store.begin(1, null, () -> () -> {});
        time.set(HOUR);
        assertStatus(HttpStatus.NOT_FOUND, () -> store.complete(pending, "迟到"));
        var current = store.begin(1, null, () -> () -> {});
        assertStatus(HttpStatus.NOT_FOUND, () -> store.fail(pending));
        store.complete(current, "新话题");
        assertThat(store.begin(1, current.id(), () -> () -> {}).history()).containsExactly("新话题");
    }

    private CaffeineCustomerConversationStore store(int maxActive, int maxMessages, int maxText) {
        return new CaffeineCustomerConversationStore(new CustomerConversationProperties(Duration.ofHours(1),
                maxActive, maxMessages, maxText, Duration.ofMinutes(1)), time::get);
    }

    private static void assertStatus(HttpStatus status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> assertThat(failure.getStatusCode()).isEqualTo(status));
    }
}
