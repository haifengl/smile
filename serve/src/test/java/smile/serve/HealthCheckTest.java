/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.serve;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;
import smile.serve.model.ModelKind;
import smile.serve.model.ModelObject;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.Matchers.greaterThan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for the SmallRye Health probes exposed under {@code /q/health}.
 */
@QuarkusTest
public class HealthCheckTest {

    @Test
    public void testHealthAggregate() {
        given()
            .when().get("/q/health")
            .then()
                .statusCode(200)
                .contentType(ContentType.JSON)
                .body("status", is("UP"));
    }

    @Test
    public void testLivenessProbe() {
        given()
            .when().get("/q/health/live")
            .then()
                .statusCode(200)
                .contentType(ContentType.JSON)
                .body("status", is("UP"));
    }

    @Test
    public void testReadinessProbe() {
        given()
            .when().get("/q/health/ready")
            .then()
                .statusCode(200)
                .contentType(ContentType.JSON)
                .body("status", is("UP"));
    }

    @Test
    public void testReadinessReportsActiveModels() {
        // Given: the test profile loads the SMILE and ONNX models under src/test/resources/model.
        given()
            .when().get("/q/health/ready")
            .then()
                .statusCode(200)
                .body("checks.find { it.name == 'smile-serve-readiness' }.data.active_models",
                      greaterThan(0));
    }

    @Test
    public void testNotReadyWithoutActiveModel() {
        // Then: a standalone server with nothing to serve is not ready.
        assertFalse(ReadinessCheck.isReady(0, false));
    }

    @Test
    public void testReadyWithActiveModel() {
        assertTrue(ReadinessCheck.isReady(1, false));
        assertTrue(ReadinessCheck.isReady(3, true));
    }

    @Test
    public void testEveryModelKindCountsTowardReadiness() {
        // Given: one catalog entry of each kind. SMILE and ONNX are counted by state instead.
        for (ModelKind kind : ModelKind.values()) {
            var models = List.of(ModelObject.of("m", 0, "owner", kind));
            // Then: a server with only, say, a reranker loaded is ready.
            assertEquals(kind.isPredictive() ? 0 : 1, ReadinessCheck.countGenerative(models), kind.name());
        }
    }

    @Test
    public void testReadyWhenEmptyInDynamicLoadMode() {
        // Then: allow-empty clients must reach the load endpoint before any model exists.
        assertTrue(ReadinessCheck.isReady(0, true));
    }

    @Test
    public void testNotReadyWhenQuarantinedUnlessAllowQuarantinedIsTrue() {
        // Even with 1 active model, a quarantined startup model marks readiness DOWN by default
        assertFalse(ReadinessCheck.isReady(1, 1, false, false));
        assertFalse(ReadinessCheck.isReady(0, 1, true, false));
        // When allowQuarantined=true, readiness reports UP if activeModels > 0 or allowEmpty
        assertTrue(ReadinessCheck.isReady(1, 1, false, true));
        assertTrue(ReadinessCheck.isReady(0, 1, true, true));
    }
}
