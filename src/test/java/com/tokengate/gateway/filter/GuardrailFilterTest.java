package com.tokengate.gateway.filter;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import com.tokengate.gateway.guardrail.PiiRedactor;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuardrailFilterTest {

    private final GuardrailFilter filter = new GuardrailFilter(new PiiRedactor());

    @Test
    void orderRunsRightAfterRateLimitFilter() {
        assertEquals(RateLimitFilter.ORDER + 1, filter.getOrder());
    }

    @Test
    void redactsPiiUpdatesContentLengthAndSetsHeaderAndAttributes() {
        String rawBody = "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"Email bob@example.com with key sk-1234567890abcdef1234\"}]}";
        byte[] rawBytes = rawBody.getBytes(StandardCharsets.UTF_8);

        MockServerHttpRequest request = MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .contentLength(rawBytes.length)
                .body(rawBody);
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<String> forwardedBody = new AtomicReference<>();
        AtomicReference<Long> forwardedContentLength = new AtomicReference<>();

        filter.filter(exchange, ex -> {
            forwardedContentLength.set(ex.getRequest().getHeaders().getContentLength());
            return DataBufferUtils.join(ex.getRequest().getBody())
                    .map(buf -> {
                        try {
                            byte[] bytes = new byte[buf.readableByteCount()];
                            buf.read(bytes);
                            return new String(bytes, StandardCharsets.UTF_8);
                        } finally {
                            DataBufferUtils.release(buf);
                        }
                    })
                    .doOnNext(forwardedBody::set)
                    .then();
        }).block();

        String expectedBody = "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"Email [REDACTED_EMAIL] with key [REDACTED_KEY]\"}]}";
        long expectedLength = expectedBody.getBytes(StandardCharsets.UTF_8).length;

        assertEquals("true", exchange.getResponse().getHeaders().getFirst(GuardrailFilter.PII_REDACTED_HEADER));
        assertEquals(Boolean.TRUE, exchange.getAttribute(GuardrailFilter.PII_REDACTED_ATTR));
        assertEquals(expectedBody, exchange.getAttribute(GuardrailFilter.REDACTED_BODY_ATTR));
        assertEquals(expectedBody, forwardedBody.get());
        assertEquals(expectedLength, forwardedContentLength.get());
    }

    @Test
    void cleanPromptPassesThroughWithFalseHeader() {
        String rawBody = "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"Hello world\"}]}";
        MockServerHttpRequest request = MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .contentLength(rawBody.getBytes(StandardCharsets.UTF_8).length)
                .body(rawBody);
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<String> forwardedBody = new AtomicReference<>();
        filter.filter(exchange, ex -> DataBufferUtils.join(ex.getRequest().getBody())
                .map(buf -> {
                    try {
                        byte[] bytes = new byte[buf.readableByteCount()];
                        buf.read(bytes);
                        return new String(bytes, StandardCharsets.UTF_8);
                    } finally {
                        DataBufferUtils.release(buf);
                    }
                })
                .doOnNext(forwardedBody::set)
                .then(Mono.empty())).block();

        assertEquals("false", exchange.getResponse().getHeaders().getFirst(GuardrailFilter.PII_REDACTED_HEADER));
        assertFalse(Boolean.TRUE.equals(exchange.getAttribute(GuardrailFilter.PII_REDACTED_ATTR)));
        assertEquals(rawBody, forwardedBody.get());
        assertTrue(forwardedBody.get().contains("Hello world"));
    }
}
