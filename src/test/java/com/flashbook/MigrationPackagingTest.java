package com.flashbook;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MigrationPackagingTest {
    @Test
    void packagesTheSchemaWithoutTheManualTestFixtures() {
        var resources = getClass().getClassLoader();
        assertThat(resources.getResource("db/migration/V1__flashbook.sql")).isNotNull();
        assertThat(resources.getResource("db/migration/V2__billing_queue.sql")).isNotNull();
        assertThat(resources.getResource("db/migration/checks.sql")).isNull();
        assertThat(resources.getResource("db/migration/race_fixture.sql")).isNull();
    }
}
