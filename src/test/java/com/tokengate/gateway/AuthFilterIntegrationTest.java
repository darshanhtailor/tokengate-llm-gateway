package com.tokengate.gateway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.tokengate.gateway.filter.ApiKeyLookup;
import com.tokengate.gateway.filter.AuthFilter;
import com.tokengate.gateway.filter.R2dbcApiKeyLookup;
import com.tokengate.gateway.filter.TenantContext;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static io.r2dbc.spi.ConnectionFactoryOptions.DATABASE;
import static io.r2dbc.spi.ConnectionFactoryOptions.DRIVER;
import static io.r2dbc.spi.ConnectionFactoryOptions.HOST;
import static io.r2dbc.spi.ConnectionFactoryOptions.PASSWORD;
import static io.r2dbc.spi.ConnectionFactoryOptions.PORT;
import static io.r2dbc.spi.ConnectionFactoryOptions.USER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class AuthFilterIntegrationTest {

    private static final String SEEDED_FREE_RAW_KEY = "tg_dev_free_000000000000000000000000";
    private static final UUID SEEDED_FREE_TENANT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final String REVOKED_RAW_KEY = "tg_test_revoked_00000000000000000000";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
    );

    private static R2dbcApiKeyLookup r2dbcApiKeyLookup;

    @BeforeAll
    static void setUpDatabase() throws Exception {
        try (Connection jdbc = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(jdbc));
            try (Liquibase liquibase = new Liquibase(
                    "db/changelog/db.changelog-master.xml",
                    new ClassLoaderResourceAccessor(),
                    database)) {
                liquibase.update("");
            }
        }

        try (Connection jdbc = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement ps = jdbc.prepareStatement(
                     "INSERT INTO api_keys (id, tenant_id, key_hash, revoked_at, created_at) "
                             + "VALUES (?, ?, ?, NOW(), NOW()) ON CONFLICT (id) DO NOTHING")) {
            ps.setObject(1, UUID.fromString("cccc3333-3333-3333-3333-333333333333"));
            ps.setObject(2, SEEDED_FREE_TENANT_ID);
            ps.setString(3, sha256Hex(REVOKED_RAW_KEY));
            ps.executeUpdate();
        }

        ConnectionFactory connectionFactory = ConnectionFactories.get(ConnectionFactoryOptions.builder()
                .option(DRIVER, "postgresql")
                .option(HOST, POSTGRES.getHost())
                .option(PORT, POSTGRES.getFirstMappedPort())
                .option(DATABASE, POSTGRES.getDatabaseName())
                .option(USER, POSTGRES.getUsername())
                .option(PASSWORD, POSTGRES.getPassword())
                .build());
        r2dbcApiKeyLookup = new R2dbcApiKeyLookup(DatabaseClient.create(connectionFactory));
    }

    @Test
    void validKeyResolvesTenantFromPostgresAndCaffeineCachePreventsDuplicateDbLookup() {
        AtomicInteger dbLookups = new AtomicInteger();
        ApiKeyLookup countingLookup = hash -> {
            dbLookups.incrementAndGet();
            return r2dbcApiKeyLookup.findActiveTenantByKeyHash(hash);
        };
        AuthFilter filter = new AuthFilter(countingLookup);

        MockServerWebExchange firstExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                        .header(AuthFilter.API_KEY_HEADER, SEEDED_FREE_RAW_KEY)
                        .build()
        );
        GatewayFilterChain firstChain = ex -> {
            TenantContext tenant = ex.getAttribute(AuthFilter.TENANT_CONTEXT_ATTR);
            assertNotNull(tenant);
            assertEquals(SEEDED_FREE_TENANT_ID, tenant.id());
            assertEquals("FREE", tenant.tier());
            assertEquals(60, tenant.rpmLimit());
            assertEquals(100_000, tenant.tpmLimit());
            assertTrue(tenant.hardCapEnabled());
            assertNotNull(ex.getResponse().getHeaders().getFirst(AuthFilter.REQUEST_ID_HEADER));
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(firstExchange, firstChain))
                .verifyComplete();

        MockServerWebExchange secondExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                        .header(AuthFilter.API_KEY_HEADER, SEEDED_FREE_RAW_KEY)
                        .build()
        );
        GatewayFilterChain secondChain = ex -> {
            TenantContext tenant = ex.getAttribute(AuthFilter.TENANT_CONTEXT_ATTR);
            assertNotNull(tenant);
            assertEquals(SEEDED_FREE_TENANT_ID, tenant.id());
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(secondExchange, secondChain))
                .verifyComplete();

        assertEquals(1, dbLookups.get(), "Second lookup should hit Caffeine cache instead of Postgres");
    }

    @Test
    void missingInvalidAndRevokedKeysReturn401() {
        AtomicInteger dbLookups = new AtomicInteger();
        ApiKeyLookup countingLookup = hash -> {
            dbLookups.incrementAndGet();
            return r2dbcApiKeyLookup.findActiveTenantByKeyHash(hash);
        };
        AuthFilter filter = new AuthFilter(countingLookup);
        GatewayFilterChain failIfCalled = ex -> Mono.error(new AssertionError("Chain must not be invoked"));

        // Missing key
        MockServerWebExchange missingExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post(AuthFilter.TARGET_PATH).build()
        );
        StepVerifier.create(filter.filter(missingExchange, failIfCalled)).verifyComplete();
        assertEquals(HttpStatus.UNAUTHORIZED, missingExchange.getResponse().getStatusCode());
        assertEquals(MediaType.APPLICATION_JSON, missingExchange.getResponse().getHeaders().getContentType());
        assertEquals(0, dbLookups.get());

        // Invalid key
        MockServerWebExchange invalidExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                        .header(AuthFilter.API_KEY_HEADER, "tg_nonexistent_key_000000000000")
                        .build()
        );
        StepVerifier.create(filter.filter(invalidExchange, failIfCalled)).verifyComplete();
        assertEquals(HttpStatus.UNAUTHORIZED, invalidExchange.getResponse().getStatusCode());
        assertEquals(MediaType.APPLICATION_JSON, invalidExchange.getResponse().getHeaders().getContentType());
        assertEquals(1, dbLookups.get());

        // Revoked key
        MockServerWebExchange revokedExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                        .header(AuthFilter.API_KEY_HEADER, REVOKED_RAW_KEY)
                        .build()
        );
        StepVerifier.create(filter.filter(revokedExchange, failIfCalled)).verifyComplete();
        assertEquals(HttpStatus.UNAUTHORIZED, revokedExchange.getResponse().getStatusCode());
        assertEquals(MediaType.APPLICATION_JSON, revokedExchange.getResponse().getHeaders().getContentType());
        assertEquals(2, dbLookups.get());
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
