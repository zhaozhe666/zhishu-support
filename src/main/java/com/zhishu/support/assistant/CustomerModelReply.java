package com.zhishu.support.assistant;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.util.LinkedHashSet;
import java.util.List;

/** 严格解释模型协议，故障或伪造出处字段不能冒充 NO_MATCH。 */
@Component
class CustomerModelReply {
    private static final int MAX_ANSWER_LENGTH = 8000;
    private static final int MAX_REPLY_LENGTH = 65536;
    private final ObjectReader reader;

    CustomerModelReply(ObjectMapper json) {
        this.reader = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    Answer decode(String raw, int candidateCount) {
        if (raw == null || raw.length() > MAX_REPLY_LENGTH) {
            throw invalid();
        }
        try {
            var result = reader.readTree(raw);
            if (!result.isObject()) {
                throw invalid();
            }
            String status = result.path("status").asString("");
            if ("NO_MATCH".equals(status) && result.size() == 1) {
                return null;
            }
            var answer = result.path("answer");
            var numbers = result.path("sourceNumbers");
            if (!"ANSWERED".equals(status) || result.size() != 3 || !answer.isString() || !numbers.isArray()
                    || numbers.isEmpty() || numbers.size() > candidateCount) {
                throw invalid();
            }
            String text = answer.asString();
            if (text.isBlank() || text.length() > MAX_ANSWER_LENGTH || CustomerAssistantService.containsInvalidText(text)) {
                throw invalid();
            }
            var selected = new LinkedHashSet<Integer>();
            for (var number : numbers) {
                if (!number.isIntegralNumber() || !number.canConvertToInt() || number.intValue() < 1
                        || number.intValue() > candidateCount || !selected.add(number.intValue())) {
                    throw invalid();
                }
            }
            return new Answer(text.strip(), List.copyOf(selected));
        } catch (RuntimeException failure) {
            // 不传回模型正文、上游异常或解析细节。
            throw invalid();
        }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "客户问答模型响应无效，请稍后重试");
    }

    record Answer(String answer, List<Integer> sourceNumbers) {
    }
}
