package com.zhishu.support.assistant;

import java.util.List;

/** 对外响应；不能将内部检索对象直接序列化给客户。 */
record CustomerAnswer(Result result, String answer, List<Source> sources, String message) {
    private static final CustomerAnswer NO_MATCH = new CustomerAnswer(Result.NO_MATCH, "", List.of(),
            "现有资料无法回答这个问题，请提交工单获取人工帮助。");

    static CustomerAnswer noMatch() {
        return NO_MATCH;
    }

    static CustomerAnswer answered(String answer, List<Source> sources) {
        return new CustomerAnswer(Result.ANSWERED, answer, List.copyOf(sources), null);
    }

    enum Result { ANSWERED, NO_MATCH }

    record Source(String documentName, List<String> headingPath, Integer pageNumber) {
    }
}
