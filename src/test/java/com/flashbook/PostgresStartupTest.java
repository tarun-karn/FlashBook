package com.flashbook;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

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

    @Test
    void healthEndpointIsUp(@Value("${local.server.port}") int port) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(5)).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("\"status\":\"UP\"");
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
