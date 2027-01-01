package com.tokengate.gateway.filter;

import java.nio.charset.StandardCharsets;

import com.tokengate.gateway.guardrail.PiiRedactor;
import com.tokengate.gateway.guardrail.PiiRedactor.RedactionResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor
public class GuardrailFilter implements GlobalFilter, Ordered {

    public static final int ORDER = RateLimitFilter.ORDER + 1;
    public static final String PII_REDACTED_HEADER = "X-PII-Redacted";
    public static final String PII_REDACTED_ATTR = "piiRedacted";
    public static final String REDACTED_BODY_ATTR = "redactedBody";

    private final PiiRedactor piiRedactor;

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        if (!HttpMethod.POST.equals(request.getMethod())
                || !AuthFilter.TARGET_PATH.equals(request.getPath().value())) {
            return chain.filter(exchange);
        }

        return DataBufferUtils.join(request.getBody())
                .map(dataBuffer -> {
                    try {
                        byte[] bytes = new byte[dataBuffer.readableByteCount()];
                        dataBuffer.read(bytes);
                        return new String(bytes, StandardCharsets.UTF_8);
                    } finally {
                        DataBufferUtils.release(dataBuffer);
                    }
                })
                .defaultIfEmpty("")
                .flatMap(bodyText -> {
                    RedactionResult result = piiRedactor.redact(bodyText);
                    exchange.getAttributes().put(PII_REDACTED_ATTR, result.redacted());
                    exchange.getAttributes().put(REDACTED_BODY_ATTR, result.sanitizedText());
                    exchange.getResponse().getHeaders().set(
                            PII_REDACTED_HEADER,
                            Boolean.toString(result.redacted())
                    );

                    byte[] bodyBytes = result.sanitizedText().getBytes(StandardCharsets.UTF_8);
                    ServerHttpRequest decoratedRequest = decorateRequest(
                            request,
                            exchange.getResponse().bufferFactory(),
                            bodyBytes,
                            result.redacted()
                    );
                    return chain.filter(exchange.mutate().request(decoratedRequest).build());
                });
    }

    private static ServerHttpRequest decorateRequest(
            ServerHttpRequest original,
            DataBufferFactory bufferFactory,
            byte[] bodyBytes,
            boolean updateContentLength
    ) {
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(original.getHeaders());
        if (updateContentLength) {
            headers.remove(HttpHeaders.TRANSFER_ENCODING);
            headers.setContentLength(bodyBytes.length);
        }

        return new ServerHttpRequestDecorator(original) {
            @Override
            public HttpHeaders getHeaders() {
                return headers;
            }

            @Override
            public Flux<DataBuffer> getBody() {
                if (bodyBytes.length == 0) {
                    return Flux.empty();
                }
                return Flux.defer(() -> Mono.just(bufferFactory.wrap(bodyBytes)));
            }
        };
    }
}
