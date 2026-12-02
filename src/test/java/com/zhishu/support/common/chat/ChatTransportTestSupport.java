package com.zhishu.support.common.chat;

import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.Duration;

public final class ChatTransportTestSupport {
    private ChatTransportTestSupport() {
    }

    public static ChatCompletionsClient withHttpClient(ObjectMapper json, HttpClient http) {
        return new ChatCompletionsClient(json) {
            @Override
            HttpClient clientFor(Duration ignored) {
                return http;
            }
        };
    }
}
