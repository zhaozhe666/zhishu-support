package com.zhishu.support.assistant;

import java.util.List;
import java.util.regex.Pattern;

record CustomerConversationContext(String question, String topic) {
    private static final int MAX_RETRIEVAL_LENGTH = 10_000;
    private static final String SEPARATOR = "\n";
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "(?:(?:那么|那|请问|所以)[，, ]*)?"
                    + "(?:要等多久|需要等多久|还要等多久|多久|多久(?:才)?能(?:生效|完成|恢复)"
                    + "|需要多久|怎么办|接下来怎么办|下一步(?:呢|怎么办)|然后呢|有别的办法吗)[？?。！! ]*");

    static CustomerConversationContext resolve(String question, List<String> history) {
        if (isFollowUp(question)) {
            for (var previous : history.reversed()) {
                if (!isFollowUp(previous)) {
                    if (previous.length() <= MAX_RETRIEVAL_LENGTH - SEPARATOR.length() - question.length()) {
                        return new CustomerConversationContext(question, previous);
                    }
                    break;
                }
            }
        }
        return new CustomerConversationContext(question, null);
    }

    String retrievalText() {
        return topic == null ? question : topic + SEPARATOR + question;
    }

    private static boolean isFollowUp(String question) {
        return FOLLOW_UP.matcher(question).matches();
    }
}
