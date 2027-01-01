package com.tokengate.gateway;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import com.tokengate.gateway.filter.AuthFilter;
import com.tokengate.gateway.filter.GuardrailFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GuardrailFilterIntegrationTest {

    private static final String SEEDED_FREE_RAW_KEY = "tg_dev_free_000000000000000000000000";
    private static final AtomicReference<String> CAPTURED_BODY = new AtomicReference<>();
    private static final AtomicReference<String> CAPTURED_CONTENT_LENGTH = new AtomicReference<>();
    private static final HttpServer UPSTREAM_SERVER = startUpstreamServer();

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
    );

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:7.4-alpine")
    ).withExposedPorts(6379);

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.r2dbc.url", () -> String.format(
                "r2dbc:postgresql://%s:%d/%s",
                POSTGRES.getHost(), POSTGRES.getFirstMappedPort(), POSTGRES.getDatabaseName()));
        registry.add("spring.r2dbc.username", POSTGRES::getUsername);
        registry.add("spring.r2dbc.password", POSTGRES::getPassword);

        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.url", POSTGRES::getJdbcUrl);
        registry.add("spring.liquibase.user", POSTGRES::getUsername);
        registry.add("spring.liquibase.password", POSTGRES::getPassword);

        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getFirstMappedPort());

        registry.add("TOKENGATE_PRIMARY_UPSTREAM_URL",
                () -> "http://127.0.0.1:" + UPSTREAM_SERVER.getAddress().getPort());
    }

    @AfterAll
    static void stopUpstreamServer() {
        UPSTREAM_SERVER.stop(0);
    }

    @Test
    void redactsEmailPhoneCardAndApiKeyBeforeForwardingAndUpdatesContentLength() throws Exception {
        String email = "alice@example.com";
        String phone = "+1-415-555-0199";
        String card = "4242 4242 4242 4242";
        String apiKey = "sk-1234567890abcdef1234";

        String payload = String.format(
                "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"Email %s phone %s card %s key %s\"}]}",
                email, phone, card, apiKey
        );
        int originalLength = payload.getBytes(StandardCharsets.UTF_8).length;

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + AuthFilter.TARGET_PATH))
                .header("Content-Type", "application/json")
                .header(AuthFilter.API_KEY_HEADER, SEEDED_FREE_RAW_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        assertEquals(200, response.statusCode());
        assertEquals("true", response.headers().firstValue(GuardrailFilter.PII_REDACTED_HEADER).orElse(null));
        assertNotNull(response.headers().firstValue(AuthFilter.REQUEST_ID_HEADER).orElse(null));

        String forwardedBody = CAPTURED_BODY.get();
        assertNotNull(forwardedBody, "Upstream must receive the forwarded request body");
        assertTrue(forwardedBody.contains("[REDACTED_EMAIL]"));
        assertTrue(forwardedBody.contains("[REDACTED_PHONE]"));
        assertTrue(forwardedBody.contains("[REDACTED_CARD]"));
        assertTrue(forwardedBody.contains("[REDACTED_KEY]"));

        assertFalse(forwardedBody.contains(email));
        assertFalse(forwardedBody.contains(phone));
        assertFalse(forwardedBody.contains(card));
        assertFalse(forwardedBody.contains(apiKey));

        int redactedLength = forwardedBody.getBytes(StandardCharsets.UTF_8).length;
        String forwardedContentLength = CAPTURED_CONTENT_LENGTH.get();
        assertNotNull(forwardedContentLength, "Upstream must receive Content-Length header");
        assertEquals(String.valueOf(redactedLength), forwardedContentLength);
        assertNotEquals(String.valueOf(originalLength), forwardedContentLength);
    }

    private static HttpServer startUpstreamServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(AuthFilter.TARGET_PATH, exchange -> {
                byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
                CAPTURED_BODY.set(new String(bodyBytes, StandardCharsets.UTF_8));
                CAPTURED_CONTENT_LENGTH.set(exchange.getRequestHeaders().getFirst("Content-Length"));

                byte[] respBytes = "{\"id\":\"chatcmpl-test\",\"choices\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, respBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(respBytes);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to start embedded upstream HTTP server", e);
        }
    }
}
