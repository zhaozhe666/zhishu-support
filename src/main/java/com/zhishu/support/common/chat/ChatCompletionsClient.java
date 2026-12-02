package com.zhishu.support.common.chat;

import com.zhishu.support.common.http.ModelHttpExchange;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/** 共享 HTTPS Chat Completions 传输，不决定业务提示词或输出协议。 */
@Component
public class ChatCompletionsClient {
    private final ObjectMapper json;
    private final ConcurrentMap<Duration, HttpClient> clients = new ConcurrentHashMap<>();

    public ChatCompletionsClient(ObjectMapper json) {
        this.json = json;
    }

    public String complete(Settings config, String systemPrompt, Map<String, ?> userData, String operation) {
        URI endpoint = configuredEndpoint(config, operation);
        try {
            var request = HttpRequest.newBuilder(endpoint)
                    .timeout(config.readTimeout())
                    .header("Authorization", "Bearer " + config.apiKey())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                            "model", config.model(), "stream", false, "messages", List.of(
                                    Map.of("role", "system", "content", systemPrompt),
                                    Map.of("role", "user", "content", json.writeValueAsString(userData))))), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response;
            try {
                response = ModelHttpExchange.await(clientFor(config.connectTimeout()), request, config.readTimeout());
            } catch (TimeoutException failure) {
                throw timedOut(operation);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw unavailable(operation);
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof HttpTimeoutException) {
                    throw timedOut(operation);
                }
                throw badResponse(operation);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw badResponse(operation);
            }
            var choice = json.readTree(response.body()).path("choices").path(0);
            var text = choice.path("message").path("content");
            var finish = choice.path("finish_reason");
            if (!text.isString() || (finish.isString() && !"stop".equals(finish.asString()))) {
                throw badResponse(operation);
            }
            return text.asString();
        } catch (ResponseStatusException safe) {
            throw safe;
        } catch (RuntimeException failure) {
            // 不暴露供应商响应、请求头或业务正文。
            throw badResponse(operation);
        }
    }

    HttpClient clientFor(Duration connectTimeout) {
        return clients.computeIfAbsent(connectTimeout, timeout -> HttpClient.newBuilder()
                .connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build());
    }

    private static URI configuredEndpoint(Settings config, String operation) {
        if (config.endpoint() == null || config.endpoint().isBlank() || config.apiKey() == null || config.apiKey().isBlank()
                || config.model() == null || config.model().isBlank() || config.model().length() > 160
                || config.model().codePoints().anyMatch(Character::isISOControl)) {
            throw unavailable(operation);
        }
        try {
            URI uri = URI.create(config.endpoint());
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getQuery() == null && uri.getFragment() == null) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // 不把配置地址附在异常中。
        }
        throw unavailable(operation);
    }

    private static ResponseStatusException unavailable(String operation) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, operation + " Chat 服务暂不可用");
    }

    private static ResponseStatusException timedOut(String operation) {
        return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, operation + "生成超时，请稍后重试");
    }

    private static ResponseStatusException badResponse(String operation) {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, operation + "生成失败，请稍后重试");
    }

    public record Settings(String endpoint, String model, String apiKey, Duration connectTimeout, Duration readTimeout) {
        public Settings {
            if (!validTimeout(connectTimeout) || !validTimeout(readTimeout)) {
                throw new IllegalArgumentException("Chat 超时必须为 1ms～5min");
            }
        }

        public Settings capReadTimeout(Duration remaining) {
            return readTimeout.compareTo(remaining) <= 0 ? this
                    : new Settings(endpoint, model, apiKey, connectTimeout, remaining);
        }

        private static boolean validTimeout(Duration duration) {
            return duration != null && duration.compareTo(Duration.ofMillis(1)) >= 0
                    && duration.compareTo(Duration.ofMinutes(5)) <= 0;
        }

        @Override
        public String toString() {
            return "Settings[connectTimeout=" + connectTimeout + ", readTimeout=" + readTimeout + "]";
        }
    }
}
