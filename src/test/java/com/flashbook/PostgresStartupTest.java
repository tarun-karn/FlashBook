package com.flashbook;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = "spring.datasource.url=${FLASHBOOK_TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "FLASHBOOK_TEST_DB_URL", matches = "jdbc:postgresql:.*")
class PostgresStartupTest {
    @Test
    void databaseSessionUsesUtc(@Autowired JdbcTemplate db) {
        assertThat(db.queryForObject("SHOW TIME ZONE", String.class)).isEqualTo("UTC");
    }

    @Value("${local.server.port}") int port;

    private HttpResponse<String> get(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Trace-Id", "client-supplied")
                .timeout(Duration.ofSeconds(5)).build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/liveness", "/readiness"})
    void healthHidesComponentDetails(String path, @Autowired ObjectMapper json) throws Exception {
        var response = get("/actuator/health" + path);
        assertThat(response.statusCode()).isEqualTo(200);
        var body = json.readTree(response.body());
        assertThat(body.path("status").asString()).isEqualTo("UP");
        if (path.isEmpty()) {
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("status", "groups");
            assertThat(body.path("groups").values()).extracting(node -> node.asString())
                    .containsExactlyInAnyOrder("liveness", "readiness");
        } else {
            assertThat(body.propertyNames()).containsExactly("status");
        }
        UUID.fromString(response.headers().firstValue("X-Trace-Id").orElseThrow());
    }

    @Test
    void rejectedRequestsGetDistinctServerIds(@Autowired ObjectMapper json) throws Exception {
        String previous = null;
        for (String path : new String[]{"/actuator/env", "/actuator/health/db", "/api/v1/events"}) {
            var response = get(path);
            assertThat(response.statusCode()).isEqualTo(401);
            String id = response.headers().firstValue("X-Trace-Id").orElseThrow();
            assertThat(UUID.fromString(id).toString()).isNotEqualTo(previous);
            assertThat(json.readTree(response.body()).path("traceId").asString()).isEqualTo(id);
            previous = id;
        }
    }

    @Test
    void flywayInstalledTheSchemaAndConcurrencyGuards(@Autowired JdbcTemplate db) {
        assertThat(db.queryForObject("""
                SELECT count(*) FROM flyway_schema_history
                WHERE version IN ('1','2') AND success
                """, Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM pg_indexes
                WHERE schemaname = current_schema()
                  AND indexname IN ('one_claim_per_show_seat', 'one_show_per_hall')
                """, Integer.class)).isEqualTo(2);
    }
}
