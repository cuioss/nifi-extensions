/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package de.cuioss.nifi.integration;

import de.cuioss.http.security.database.ApacheCVEAttackDatabase;
import de.cuioss.http.security.database.AttackTestCase;
import de.cuioss.http.security.database.ModSecurityCRSAttackDatabase;
import de.cuioss.http.security.database.OWASPTop10AttackDatabase;
import de.cuioss.test.generator.Generators;
import de.cuioss.test.generator.TypedGenerator;
import de.cuioss.test.generator.junit.EnableGeneratorController;
import de.cuioss.test.generator.junit.parameterized.TypeGeneratorSource;
import io.restassured.builder.RequestSpecBuilder;
import io.restassured.config.RestAssuredConfig;
import io.restassured.config.SSLConfig;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ArgumentsSource;

import java.net.http.HttpClient;
import java.time.Duration;

import static de.cuioss.nifi.integration.IntegrationTestSupport.*;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for the RestApiGateway processor with embedded Jetty.
 *
 * <p>Tests send HTTPS requests directly to the RestApiGateway on port 9443,
 * which handles JWT authentication internally via the shared
 * {@code JwtIssuerConfigService} controller service. Unlike the NiFi flow
 * pipeline (port 7777), the gateway sends HTTPS responses directly — no
 * HandleHttpResponse processor involved.
 *
 * <p>Routes configured in flow.json:
 * <ul>
 *   <li>{@code /api/data} — GET and POST (authenticated)</li>
 *   <li>{@code /api/admin} — GET only (requires ADMIN role)</li>
 *   <li>{@code /api/validated} — POST only (JSON Schema validated via file path)</li>
 *   <li>{@code /api/inline-validated} — POST only (JSON Schema validated via inline JSON)</li>
 *   <li>{@code /api/items/{itemId}} — GET only (path-parameter route; extracts {@code rest.api.pathparam.itemId})</li>
 *   <li>{@code /api/upload} — POST only (tracking-mode=attachments, min=1, max=5)</li>
 *   <li>{@code /attachments/{parentTraceId}} — POST only (built-in attachment endpoint)</li>
 *   <li>{@code /metrics} — GET only (management, loopback or JWT auth)</li>
 *   <li>{@code /health} — GET only (management, loopback or JWT auth)</li>
 * </ul>
 *
 * <p>Requires Docker containers to be running (NiFi HTTPS on port 9443, Keycloak on 9085).
 * Activated via the {@code integration-tests} Maven profile.
 */
@NullMarked
@EnableGeneratorController
@DisplayName("RestApiGateway Integration Tests")
class RestApiGatewayIT {

    private static RequestSpecification authSpec;
    private static RequestSpecification noAuthSpec;

    @BeforeAll
    static void setUp() throws Exception {
        HttpClient httpClient = HttpClient.newBuilder()
                .sslContext(createSslContext())
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        waitForEndpoint(httpClient, GATEWAY_BASE + "/api/data", Duration.ofSeconds(120));

        String token = fetchKeycloakToken(httpClient,
                KEYCLOAK_TOKEN_ENDPOINT, CLIENT_ID, null, TEST_USER, TEST_USER_PASSWORD);

        var sslConfig = RestAssuredConfig.config()
                .sslConfig(SSLConfig.sslConfig().trustStore(
                        "src/main/docker/certificates/truststore.p12",
                        "password"));

        authSpec = new RequestSpecBuilder()
                .setBaseUri(GATEWAY_BASE)
                .setConfig(sslConfig)
                .addHeader("Authorization", "Bearer " + token)
                .setContentType(ContentType.JSON)
                .build();

        noAuthSpec = new RequestSpecBuilder()
                .setBaseUri(GATEWAY_BASE)
                .setConfig(sslConfig)
                .build();
    }

    // ── Data Endpoint ───────────────────────────────────────────────────

    @Nested
    @DisplayName("Data Endpoint")
    class DataEndpointTests {

        @Test
        @DisplayName("should return 200 OK for GET /api/data with valid JWT")
        void shouldAcceptDataGetWithValidJwt() {
            given().spec(authSpec)
                    .when()
                    .get("/api/data")
                    .then()
                    .statusCode(200)
                    .body(not(emptyString()));
        }

        @Test
        @DisplayName("should return 202 Accepted for POST /api/data with traceId and Location header")
        void shouldAcceptDataPostWithValidJwt() {
            given().spec(authSpec)
                    .body("{\"key\": \"value\"}")
                    .when()
                    .post("/api/data")
                    .then()
                    .statusCode(202)
                    .header("Location", containsString("/status/"))
                    .body("status", equalTo("accepted"))
                    .body("traceId", notNullValue())
                    .body("_links.status.href", startsWith("/status/"));
        }

        @Test
        @DisplayName("should return 401 for GET /api/data without JWT")
        void shouldReturn401ForDataGetWithoutJwt() {
            given().spec(noAuthSpec)
                    .when()
                    .get("/api/data")
                    .then()
                    .statusCode(401);
        }

        @Test
        @DisplayName("should return 401 for GET /api/data with malformed JWT")
        void shouldReturn401ForDataGetWithInvalidJwt() {
            given().spec(noAuthSpec)
                    .header("Authorization", "Bearer not-a-valid-jwt")
                    .when()
                    .get("/api/data")
                    .then()
                    .statusCode(401);
        }

        @Test
        @DisplayName("should return 401 for POST /api/data without JWT")
        void shouldReturn401ForDataPostWithoutJwt() {
            given().spec(noAuthSpec)
                    .contentType(ContentType.JSON)
                    .body("{\"key\": \"value\"}")
                    .when()
                    .post("/api/data")
                    .then()
                    .statusCode(401);
        }
    }

    // ── Path-Parameter Routes ───────────────────────────────────────────

    @Nested
    @DisplayName("Path-Parameter Routes")
    class PathParameterRouteTests {

        @ParameterizedTest
        @TypeGeneratorSource(value = ItemIdGenerator.class, count = 3)
        @DisplayName("should return 200 OK for GET /api/items/{itemId} matching the parameterized route")
        void shouldMatchParameterizedRoute(String itemId) {
            given().spec(authSpec)
                    .when()
                    .get("/api/items/" + itemId)
                    .then()
                    .statusCode(200)
                    .body(not(emptyString()));
        }

        @ParameterizedTest
        @TypeGeneratorSource(value = ItemIdGenerator.class, count = 3)
        @DisplayName("should match the parameterized route for a different generated path-parameter value")
        void shouldMatchParameterizedRouteForDifferentValue(String itemId) {
            given().spec(authSpec)
                    .when()
                    .get("/api/items/" + itemId)
                    .then()
                    .statusCode(200);
        }

        public static final class ItemIdGenerator implements TypedGenerator<String> {

            private final TypedGenerator<String> letters = Generators.letterStrings(1, 12);

            @Override
            public String next() {
                return letters.next();
            }

            @Override
            public Class<String> getType() {
                return String.class;
            }
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @ArgumentsSource(OWASPTop10AttackDatabase.ArgumentsProvider.class)
        @DisplayName("should handle OWASP attack in {itemId} path parameter safely (non-2xx)")
        void shouldHandleOwaspAttackInItemId(AttackTestCase testCase) {
            assertAttackItemIdRejected(testCase);
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @ArgumentsSource(ApacheCVEAttackDatabase.ArgumentsProvider.class)
        @DisplayName("should handle Apache CVE attack in {itemId} path parameter safely (non-2xx)")
        void shouldHandleApacheCveAttackInItemId(AttackTestCase testCase) {
            assertAttackItemIdRejected(testCase);
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @ArgumentsSource(ModSecurityCRSAttackDatabase.ArgumentsProvider.class)
        @DisplayName("should handle ModSecurity CRS attack in {itemId} path parameter safely (non-2xx)")
        void shouldHandleModSecurityAttackInItemId(AttackTestCase testCase) {
            assertAttackItemIdRejected(testCase);
        }

        /**
         * Feeds an attack string into the {@code {itemId}} path-parameter segment of
         * the live gateway and asserts the gateway does not return a 2xx success — the
         * security pipeline rejects the adversarial value (400) or the router declines
         * to match it (404).
         *
         * <p>No transport-level exception is caught here, deliberately. REST Assured
         * URL-encodes the path segment, so every attack string in the OWASP / Apache
         * CVE / ModSecurity CRS databases forms a valid HTTP request and yields a real
         * status code. Any exception that does escape this call therefore signals an
         * unreachable or crashed gateway (for example {@link java.net.ConnectException}),
         * which must fail the test rather than be swallowed into a vacuous pass.
         */
        private void assertAttackItemIdRejected(AttackTestCase testCase) {
            int status = given().spec(authSpec)
                    .when()
                    .get("/api/items/{itemId}", testCase.attackString())
                    .then()
                    .extract()
                    .statusCode();
            // A 401/403 means the class-level token was itself rejected (typically expired
            // mid-run against Keycloak's default access-token lifespan). Accepting that as
            // "non-2xx = safe" would make every remaining attack case pass vacuously, so
            // fail loudly instead of silently swallowing the auth failure.
            assertNotEquals(401, status,
                    "Authentication failed (401) for adversarial itemId — token likely expired "
                            + "mid-run; assertion would be vacuous: " + testCase.attackDescription());
            assertNotEquals(403, status,
                    "Authorization failed (403) for adversarial itemId — unexpected for an "
                            + "authenticated attack request: " + testCase.attackDescription());
            // The security pipeline rejects the adversarial value (400) or the router declines
            // to match it (404); either way the gateway must not return a 2xx success.
            assertTrue(status < 200 || status >= 300,
                    "Expected non-2xx for adversarial itemId: " + testCase.attackDescription()
                            + " (got " + status + ")");
        }

        @Test
        @DisplayName("should return 404 for a request that does not fit the single-segment template")
        void shouldReturn404ForNonMatchingPath() {
            // /api/items/123/extra has an extra segment the {itemId} single-segment template cannot match,
            // and no other route claims it.
            given().spec(authSpec)
                    .when()
                    .get("/api/items/123/extra")
                    .then()
                    .statusCode(404);
        }

        @Test
        @DisplayName("should return 401 for GET /api/items/{itemId} without JWT")
        void shouldReturn401ForParameterizedRouteWithoutJwt() {
            given().spec(noAuthSpec)
                    .when()
                    .get("/api/items/123")
                    .then()
                    .statusCode(401);
        }
    }

    // ── Management Endpoints ────────────────────────────────────────────

    @Nested
    @DisplayName("Management Endpoints")
    class ManagementEndpointTests {

        // Note: integration tests connect from the host through Docker port forwarding,
        // so the gateway sees the Docker bridge IP — loopback bypass does NOT apply.
        // All management tests must use JWT Bearer auth.

        @Test
        @DisplayName("should return 200 with Prometheus metrics via JWT Bearer auth")
        void shouldReturnPrometheusMetrics() {
            given().spec(authSpec)
                    .when()
                    .get("/metrics")
                    .then()
                    .statusCode(200)
                    .contentType(containsString("text/plain"))
                    .body(containsString("nifi_jwt_validations_total"))
                    .body(containsString("nifi_gateway_events_total"));
        }

        @Test
        @DisplayName("should return 200 with JSON metrics when Accept: application/json")
        void shouldReturnJsonMetrics() {
            given().spec(authSpec)
                    .accept(ContentType.JSON)
                    .when()
                    .get("/metrics")
                    .then()
                    .statusCode(200)
                    .contentType(containsString("application/json"))
                    .body("tokenValidation", notNullValue())
                    .body("gatewayEvents", notNullValue());
        }

        @Test
        @DisplayName("should return 405 for POST on /metrics")
        void shouldReturn405ForPostOnMetrics() {
            given().spec(authSpec)
                    .when()
                    .post("/metrics")
                    .then()
                    .statusCode(405);
        }

        @Test
        @DisplayName("should return 401 for GET /metrics without auth")
        void shouldReturn401ForMetricsWithoutAuth() {
            given().spec(noAuthSpec)
                    .when()
                    .get("/metrics")
                    .then()
                    .statusCode(401);
        }

        @Test
        @DisplayName("should return 401 for GET /metrics with invalid JWT")
        void shouldReturn401ForMetricsWithInvalidJwt() {
            given().spec(noAuthSpec)
                    .header("Authorization", "Bearer not-a-valid-jwt")
                    .when()
                    .get("/metrics")
                    .then()
                    .statusCode(401);
        }

        @Test
        @DisplayName("should return 200 for GET /health via JWT Bearer auth")
        void shouldReturnHealthWithBearerToken() {
            given().spec(authSpec)
                    .when()
                    .get("/health")
                    .then()
                    .statusCode(200)
                    .contentType(containsString("application/json"))
                    .body("status", equalTo("UP"))
                    .body("timestamp", notNullValue());
        }

        @Test
        @DisplayName("should return 405 for POST on /health")
        void shouldReturn405ForPostOnHealth() {
            given().spec(authSpec)
                    .when()
                    .post("/health")
                    .then()
                    .statusCode(405);
        }

        @Test
        @DisplayName("should return 401 for GET /health without auth")
        void shouldReturn401ForHealthWithoutAuth() {
            given().spec(noAuthSpec)
                    .when()
                    .get("/health")
                    .then()
                    .statusCode(401);
        }
    }

    // ── Request Tracking ──────────────────────────────────────────────────

    @Nested
    @DisplayName("Request Tracking")
    class RequestTrackingTests {

        @Test
        @DisplayName("should return ACCEPTED status when polling with traceId from POST")
        void shouldReturnAcceptedStatusForTrackedRequest() {
            // Submit a tracked request
            String traceId = given().spec(authSpec)
                    .body("{\"key\": \"value\"}")
                    .when()
                    .post("/api/data")
                    .then()
                    .statusCode(202)
                    .extract()
                    .path("traceId");

            // Poll for status
            given().spec(authSpec)
                    .when()
                    .get("/status/" + traceId)
                    .then()
                    .statusCode(200)
                    .contentType(containsString("application/json"))
                    .body("traceId", equalTo(traceId))
                    .body("status", equalTo("ACCEPTED"))
                    .body("acceptedAt", notNullValue())
                    .body("updatedAt", notNullValue());
        }

        @Test
        @DisplayName("should return 404 for unknown traceId")
        void shouldReturn404ForUnknownTraceId() {
            given().spec(authSpec)
                    .when()
                    .get("/status/00000000-0000-0000-0000-000000000000")
                    .then()
                    .statusCode(404)
                    .contentType(containsString("application/problem+json"))
                    .body("title", equalTo("Not Found"))
                    .body("status", equalTo(404));
        }

        @Test
        @DisplayName("should return 400 for invalid UUID format")
        void shouldReturn400ForInvalidUuid() {
            given().spec(authSpec)
                    .when()
                    .get("/status/not-a-uuid")
                    .then()
                    .statusCode(400)
                    .contentType(containsString("application/problem+json"))
                    .body("title", equalTo("Bad Request"));
        }

        @Test
        @DisplayName("should return 400 for missing traceId in status path")
        void shouldReturn400ForMissingTraceId() {
            given().spec(authSpec)
                    .when()
                    .get("/status/")
                    .then()
                    .statusCode(400);
        }

        @Test
        @DisplayName("should return 401 for status endpoint without auth")
        void shouldReturn401ForStatusWithoutAuth() {
            given().spec(noAuthSpec)
                    .when()
                    .get("/status/00000000-0000-0000-0000-000000000000")
                    .then()
                    .statusCode(401);
        }

        @Test
        @DisplayName("should include parentTraceId when X-Parent-Trace-Id header is provided")
        void shouldIncludeParentTraceIdWhenHeaderProvided() {
            // First request to get a traceId
            String parentTraceId = given().spec(authSpec)
                    .body("{\"key\": \"parent\"}")
                    .when()
                    .post("/api/data")
                    .then()
                    .statusCode(202)
                    .extract()
                    .path("traceId");

            // Second request with parent trace header
            String childTraceId = given().spec(authSpec)
                    .header("X-Parent-Trace-Id", parentTraceId)
                    .body("{\"key\": \"child\"}")
                    .when()
                    .post("/api/data")
                    .then()
                    .statusCode(202)
                    .extract()
                    .path("traceId");

            // Verify child status includes parentTraceId
            given().spec(authSpec)
                    .when()
                    .get("/status/" + childTraceId)
                    .then()
                    .statusCode(200)
                    .body("traceId", equalTo(childTraceId))
                    .body("parentTraceId", equalTo(parentTraceId));
        }

        @Test
        @DisplayName("should surface flow-seeded errorTitle/errorDetail as error.title/error.detail")
        void shouldSurfaceFlowSeededErrorObject() {
            // The "ReplaceText (upload error seed)" processor in flow.json seeds errorTitle and
            // errorDetail into the cached entry on the /api/upload branch. That branch has its own
            // Fetch -> ReplaceText -> Put chain, deliberately separate from the "(expiry)" chain
            // fed by "Wait (sandbox-expiry)": the expiry chain performs the
            // COLLECTING_ATTACHMENTS -> PROCESSED transition that AttachmentFlowIT depends on and
            // must NOT gain error fields. This test proves the cache -> HTTP response path
            // end-to-end: the seeded fields must come back as a nested RFC 9457 error object even
            // though the status is PROCESSED — i.e. not REJECTED/ERROR — which also exercises the
            // removed status gating against a live container.
            String parentTraceId = given().spec(authSpec)
                    .body("{\"document\": \"error-object-roundtrip\"}")
                    .when()
                    .post("/api/upload")
                    .then()
                    .statusCode(202)
                    .extract()
                    .path("traceId");

            given().spec(authSpec)
                    .body("{\"file\": \"trigger-attachment\"}")
                    .when()
                    .post("/attachments/" + parentTraceId)
                    .then()
                    .statusCode(202);

            // Budget deliberately exceeds the 30 sec "Expiration Duration" of
            // "Wait (wait-for-attachments)" in flow.json. Both of that processor's outlets --
            // "success" (the Notify release, about 2 s in a local run) and "expired" (the
            // fallback at 30 s) -- feed the same upload seed chain, so the seeded fields arrive
            // either way and this test is about the cache -> response round-trip, not about
            // which outlet fired. The release is that fast only because the processor sets a
            // 1 sec "Wait Penalty Duration": without it the processor keeps re-evaluating the
            // oldest waiting upload, and an upload that never receives an attachment
            // (AttachmentFlowIT leaves several) holds every later parent back until it expires.
            // A budget equal to the expiration made the two coincide and the assertion raced the
            // fallback, which produced an observed CI flake that passed on an unmodified re-run.
            await().atMost(Duration.ofSeconds(60))
                    .pollInterval(Duration.ofSeconds(1))
                    .untilAsserted(() ->
                            given().spec(authSpec)
                                    .when()
                                    .get("/status/" + parentTraceId)
                                    .then()
                                    .statusCode(200)
                                    .body("error.title", equalTo("Attachment Merge Warning"))
                                    .body("error.detail", equalTo(
                                            "One attachment exceeded the inline size budget "
                                                    + "and was stored by reference")));
        }

        @Test
        @DisplayName("should return 200 OK for GET on tracked route (no tracking for GET)")
        void shouldReturn200ForGetOnTrackedRoute() {
            given().spec(authSpec)
                    .when()
                    .get("/api/data")
                    .then()
                    .statusCode(200)
                    .body(not(containsString("traceId")));
        }
    }

    // ── Error Handling ──────────────────────────────────────────────────

    @Nested
    @DisplayName("Error Handling")
    class ErrorHandlingTests {

        @Test
        @DisplayName("should return 404 for non-existent route")
        void shouldReturn404ForUnknownRoute() {
            given().spec(authSpec)
                    .when()
                    .get("/api/nonexistent")
                    .then()
                    .statusCode(404);
        }

        @Test
        @DisplayName("should return 404 for disabled route")
        void disabledRouteReturns404() {
            given().spec(authSpec)
                    .when()
                    .get("/api/disabled")
                    .then()
                    .statusCode(404);
        }

        @Test
        @DisplayName("should return 404 for removed /api/health route")
        void shouldReturn404ForRemovedHealthRoute() {
            given().spec(authSpec)
                    .when()
                    .get("/api/health")
                    .then()
                    .statusCode(404);
        }

        @Test
        @DisplayName("should return 405 for DELETE on /api/data")
        void shouldReturn405ForDeleteOnData() {
            given().spec(authSpec)
                    .when()
                    .delete("/api/data")
                    .then()
                    .statusCode(405);
        }

        @Test
        @DisplayName("should return 401 for token signed by different realm")
        void shouldReturn401ForTokenFromWrongRealm() throws Exception {
            HttpClient httpClient = HttpClient.newBuilder()
                    .sslContext(createSslContext())
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();
            String otherToken = fetchKeycloakToken(httpClient,
                    OTHER_REALM_TOKEN_ENDPOINT, OTHER_CLIENT_ID, OTHER_CLIENT_SECRET,
                    OTHER_USER, OTHER_USER_PASSWORD);

            given().spec(noAuthSpec)
                    .header("Authorization", "Bearer " + otherToken)
                    .when()
                    .get("/api/data")
                    .then()
                    .statusCode(401);
        }

        @Test
        @DisplayName("should return 413 for oversized request body")
        void shouldReturn413ForOversizedBody() {
            // Create a body larger than 1MB (max request size = 1048576 bytes)
            String oversizedBody = "x".repeat(1_048_577);

            given().spec(authSpec)
                    .contentType(ContentType.JSON)
                    .body(oversizedBody)
                    .when()
                    .post("/api/data")
                    .then()
                    .statusCode(413);
        }
    }

    // ── Authorization Tests ──────────────────────────────────────────────

    @Nested
    @DisplayName("Authorization")
    class AuthorizationTests {

        @Test
        @DisplayName("should return 403 when token lacks required ADMIN role")
        void shouldReturn403WhenTokenLacksRequiredRole() {
            // testUser has 'read' role but NOT 'ADMIN' role
            given().spec(authSpec)
                    .when()
                    .get("/api/admin")
                    .then()
                    .statusCode(403)
                    .contentType(containsString("application/problem+json"));
        }
    }

    // ── Sandbox Routes (auth-mode=none, required-scopes) ─────────────────

    /**
     * Covers the two auth-mode / scope branches documented in
     * doc/architecture/gateway.adoc "Auth-Mode Dispatch" that no other route exercises.
     * The routes are defined in nifi/conf/cui-nifi-extensions.properties.
     */
    @Nested
    @DisplayName("Sandbox Routes")
    class SandboxRouteTests {

        @Test
        @DisplayName("auth-mode=none route should return 200 without any token")
        void anonymousRouteShouldAcceptRequestWithoutToken() {
            // Arrange: noAuthSpec deliberately carries no Authorization header.
            // Act + Assert: auth-mode=none means the request is served anonymously
            // rather than rejected with the 401 every BEARER route returns.
            given().spec(noAuthSpec)
                    .when()
                    .get("/api/sandbox/anonymous")
                    .then()
                    .statusCode(200);
        }

        @Test
        @DisplayName("auth-mode=none route should still return 200 when a token is supplied")
        void anonymousRouteShouldAcceptRequestWithToken() {
            // A token is not required, but supplying one must not break the route.
            given().spec(authSpec)
                    .when()
                    .get("/api/sandbox/anonymous")
                    .then()
                    .statusCode(200);
        }

        @Test
        @DisplayName("required-scopes route should return 200 when the token carries the scope")
        void scopedRouteShouldAcceptTokenWithRequiredScope() {
            // The route requires 'profile', which Keycloak includes in the test token
            // (scope: "openid profile email"), so authorization passes.
            given().spec(authSpec)
                    .when()
                    .get("/api/sandbox/scoped")
                    .then()
                    .statusCode(200);
        }

        @Test
        @DisplayName("required-scopes route should return 403 insufficient_scope when the scope is absent")
        void scopedRouteShouldRejectTokenMissingRequiredScope() {
            // Same valid token as above — the only reason for rejection is the missing
            // 'sandbox:write' scope, which distinguishes this from a 401 auth failure.
            given().spec(authSpec)
                    .when()
                    .get("/api/sandbox/scoped-denied")
                    .then()
                    .statusCode(403)
                    .contentType(containsString("application/problem+json"))
                    .body("detail", containsString("sandbox:write"));
        }

        @Test
        @DisplayName("required-scopes route should return 401 rather than 403 without a token")
        void scopedRouteShouldReturn401WithoutToken() {
            // Guards the ordering: authentication is evaluated before scope
            // authorization, so a missing token is a 401, not a scope 403.
            given().spec(noAuthSpec)
                    .when()
                    .get("/api/sandbox/scoped")
                    .then()
                    .statusCode(401);
        }
    }

    // ── Schema Validation Tests ──────────────────────────────────────────

    @Nested
    @DisplayName("Schema Validation")
    class SchemaValidationTests {

        @Test
        @DisplayName("should return 202 for POST /api/validated with valid body")
        void shouldAcceptValidBody() {
            given().spec(authSpec)
                    .body("{\"name\": \"Alice\", \"age\": 30}")
                    .when()
                    .post("/api/validated")
                    .then()
                    .statusCode(202);
        }

        @Test
        @DisplayName("should return 422 for POST /api/validated with missing required field")
        void shouldReject422ForMissingRequiredField() {
            given().spec(authSpec)
                    .body("{\"age\": 25}")
                    .when()
                    .post("/api/validated")
                    .then()
                    .statusCode(422)
                    .contentType(containsString("application/problem+json"))
                    .body("title", equalTo("Unprocessable Content"))
                    .body("status", equalTo(422))
                    .body("violations", notNullValue())
                    .body("violations.size()", greaterThanOrEqualTo(1));
        }

        @Test
        @DisplayName("should return 422 for POST /api/validated with wrong field type")
        void shouldReject422ForWrongFieldType() {
            given().spec(authSpec)
                    .body("{\"name\": \"Alice\", \"age\": \"not-a-number\"}")
                    .when()
                    .post("/api/validated")
                    .then()
                    .statusCode(422)
                    .contentType(containsString("application/problem+json"))
                    .body("violations", notNullValue());
        }

        @Test
        @DisplayName("should return 422 with violations array containing pointer and message")
        void shouldReturnViolationsArrayWithPointerAndMessage() {
            given().spec(authSpec)
                    .body("{\"age\": 25}")
                    .when()
                    .post("/api/validated")
                    .then()
                    .statusCode(422)
                    .body("violations[0].pointer", notNullValue())
                    .body("violations[0].message", notNullValue());
        }

        @Test
        @DisplayName("should return 422 for POST /api/validated with empty body")
        void shouldReject422ForEmptyBody() {
            given().spec(authSpec)
                    .contentType(ContentType.JSON)
                    .when()
                    .post("/api/validated")
                    .then()
                    .statusCode(422)
                    .contentType(containsString("application/problem+json"));
        }

        @Test
        @DisplayName("should return 422 for POST /api/validated with malformed JSON")
        void shouldReject422ForMalformedJson() {
            given().spec(authSpec)
                    .body("not valid json {{{")
                    .when()
                    .post("/api/validated")
                    .then()
                    .statusCode(422)
                    .contentType(containsString("application/problem+json"))
                    .body("violations", notNullValue())
                    .body("violations.size()", greaterThanOrEqualTo(1));
        }

        @Test
        @DisplayName("should return 422 for POST /api/validated with additional properties")
        void shouldReject422ForAdditionalProperties() {
            given().spec(authSpec)
                    .body("{\"name\": \"Alice\", \"extra\": true}")
                    .when()
                    .post("/api/validated")
                    .then()
                    .statusCode(422)
                    .contentType(containsString("application/problem+json"))
                    .body("violations", notNullValue());
        }

        @Test
        @DisplayName("should return 405 for GET on /api/validated")
        void shouldReturn405ForGetOnValidated() {
            given().spec(authSpec)
                    .when()
                    .get("/api/validated")
                    .then()
                    .statusCode(405);
        }
    }

    // ── Inline Schema Validation Tests ─────────────────────────────────

    @Nested
    @DisplayName("Inline Schema Validation")
    class InlineSchemaValidationTests {

        @Test
        @DisplayName("should return 202 for POST /api/inline-validated with valid body")
        void shouldAcceptValidBodyOnInlineSchemaRoute() {
            given().spec(authSpec)
                    .body("{\"name\": \"Alice\"}")
                    .when()
                    .post("/api/inline-validated")
                    .then()
                    .statusCode(202);
        }

        @Test
        @DisplayName("should return 422 for POST /api/inline-validated with missing required field")
        void shouldReject422ForInvalidBodyOnInlineSchemaRoute() {
            given().spec(authSpec)
                    .body("{\"age\": 25}")
                    .when()
                    .post("/api/inline-validated")
                    .then()
                    .statusCode(422)
                    .contentType(containsString("application/problem+json"))
                    .body("title", equalTo("Unprocessable Content"))
                    .body("violations", notNullValue())
                    .body("violations.size()", greaterThanOrEqualTo(1));
        }
    }

    // ── Proxy Context Path ──────────────────────────────────────────────

    @Nested
    @DisplayName("Proxy Context Path")
    class ProxyContextPathTests {

        // Simulates nginx proxy_pass with no trailing slash: the reverse proxy
        // forwards the prefixed path (/nifi-proxy/...) and advertises the prefix
        // via X-ProxyContextPath. The gateway must strip the prefix before routing
        // (DEFECT A) and prepend it to the status URLs it returns (DEFECT B).
        private static final String PROXY_PREFIX = "/nifi-proxy";
        private static final String PROXY_HEADER = "X-ProxyContextPath";

        @Test
        @DisplayName("DEFECT A: GET /nifi-proxy/health with X-ProxyContextPath resolves to the health handler (200)")
        void shouldRouteProxiedManagementEndpoint() {
            given().spec(authSpec)
                    .header(PROXY_HEADER, PROXY_PREFIX)
                    .when()
                    .get(PROXY_PREFIX + "/health")
                    .then()
                    .statusCode(200)
                    .contentType(containsString("application/json"))
                    .body("status", equalTo("UP"));
        }

        @Test
        @DisplayName("DEFECT A+B: POST /nifi-proxy/api/data returns 202 with the prefix in Location and status link")
        void shouldRouteProxiedDataEndpointAndPrefixStatusLinks() {
            given().spec(authSpec)
                    .header(PROXY_HEADER, PROXY_PREFIX)
                    .body("{\"key\": \"value\"}")
                    .when()
                    .post(PROXY_PREFIX + "/api/data")
                    .then()
                    .statusCode(202)
                    .header("Location", containsString(PROXY_PREFIX + "/status/"))
                    .body("status", equalTo("accepted"))
                    .body("traceId", notNullValue())
                    .body("_links.status.href", startsWith(PROXY_PREFIX + "/status/"));
        }
    }

    // ── Checks of incoming requests ─────────────────────────────────────────

    @Nested
    @DisplayName("Request Checks")
    class RequestCheckTests {

        // The IT flow sets allow-encoded-line-breaks-in-headers to true and leaves the other three
        // request checks at their strict default — see flow.json.gz. What each setting does is
        // unit-tested in GatewayRequestHandlerTest.

        @Test
        @DisplayName("accepts an encoded line break in a header, because the flow allows it")
        void shouldAcceptEncodedLineBreakInHeader() {
            given().spec(authSpec)
                    .header("Referer", "https://example.com/?text=x%0D%0Ay")
                    .when()
                    .get("/api/data")
                    .then()
                    .statusCode(200);
        }

        @Test
        @DisplayName("accepts a query value with a space and an umlaut")
        void shouldAcceptEncodedQueryValue() {
            given().spec(authSpec)
                    .queryParam("city", "Köln am Rhein")
                    .when()
                    .get("/api/data")
                    .then()
                    .statusCode(200);
        }

        @Test
        @DisplayName("refuses a query value that is not encoded in UTF-8")
        void shouldRefuseBrokenEncodingInQuery() {
            given().spec(authSpec)
                    .urlEncodingEnabled(false)
                    .when()
                    .get("/api/data?city=K%F6ln")
                    .then()
                    .statusCode(400)
                    .contentType("application/problem+json")
                    .body("detail", containsString("Invalid URL encoding"));
        }

        @Test
        @DisplayName("refuses a path parameter by default")
        void shouldRefusePathParameter() {
            given().spec(authSpec)
                    .urlEncodingEnabled(false)
                    .when()
                    .get("/api/items/a;color=red")
                    .then()
                    .statusCode(400)
                    .contentType("application/problem+json")
                    .body("detail", containsString("Matrix parameter"));
        }

        @Test
        @DisplayName("refuses a header that starts with a script scheme by default")
        void shouldRefuseScriptSchemeInHeader() {
            given().spec(authSpec)
                    .header("Referer", "javascript:alert(1)")
                    .when()
                    .get("/api/data")
                    .then()
                    .statusCode(400)
                    .contentType("application/problem+json")
                    .body("detail", containsString("Suspicious pattern"));
        }
    }

    // ── Forwarded Header Resolution (full adoption) ─────────────────────────

    @Nested
    @DisplayName("Forwarded Header Resolution")
    class ForwardedHeaderResolutionTests {

        // The IT flow configures the RestApiGateway with trust-all (honors the forwarded
        // scheme/host/port), trusted-proxies (honors the forwarded client IP), and the
        // 'defaults' security preset — see flow.json.gz. These cases exercise the newly
        // adopted scheme/host/port (Location header) and client-IP (audit) forwarded paths
        // end-to-end against the live container; the resolution semantics themselves are
        // unit-tested in ForwardedRequestResolverTest.

        @Test
        @DisplayName("reflects X-Forwarded-Proto/-Host/-Port in the 202 Location header under trust-all")
        void shouldReflectForwardedSchemeHostPortInLocation() {
            given().spec(authSpec)
                    .header("X-Forwarded-Proto", "https")
                    .header("X-Forwarded-Host", "proxy.example.com")
                    .header("X-Forwarded-Port", "8443")
                    .body("{\"key\": \"value\"}")
                    .when()
                    .post("/api/data")
                    .then()
                    .statusCode(202)
                    .header("Location", startsWith("https://proxy.example.com:8443"))
                    .header("Location", containsString("/status/"))
                    .body("status", equalTo("accepted"))
                    .body("traceId", notNullValue());
        }

        @Test
        @DisplayName("combines forwarded scheme/host/port with the proxy context-path prefix in Location")
        void shouldReflectForwardedSchemeHostPortAndContextPathTogether() {
            given().spec(authSpec)
                    .header("X-Forwarded-Proto", "https")
                    .header("X-Forwarded-Host", "proxy.example.com")
                    .header("X-Forwarded-Port", "8443")
                    .header("X-ProxyContextPath", "/nifi-proxy")
                    .body("{\"key\": \"value\"}")
                    .when()
                    .post("/nifi-proxy/api/data")
                    .then()
                    .statusCode(202)
                    .header("Location", startsWith("https://proxy.example.com:8443/nifi-proxy/status/"))
                    .body("status", equalTo("accepted"))
                    .body("_links.status.href", startsWith("/nifi-proxy/status/"));
        }

        @Test
        @DisplayName("honors an X-Forwarded-For chain end-to-end with trusted-proxies configured")
        void shouldHonorForwardedClientIpWithTrustedProxies() {
            // With trusted-proxies configured the gateway resolves the forwarded client IP for
            // audit and rate-limit logging. That resolution logic is asserted at the unit level
            // in ForwardedRequestResolverTest. Here we verify the forwarded chain is accepted
            // end-to-end and the request still succeeds, proving the new trusted-proxies and
            // security-config.preset properties are valid and honored by the live processor.
            //
            // NOTE: this asserts only that the forwarded chain is accepted, not that 203.0.113.7
            // is the RESOLVED client IP. The resolved client IP is currently surfaced only in
            // (a) audit logs and (b) the http.remote.host FlowFile attribute, which flows into the
            // downstream NiFi pipeline — neither is present in the gateway's direct HTTPS response
            // that this IT observes on port 9443. So an end-to-end assertion of the honored client
            // IP is not available here; strengthening it requires exposing the resolved client IP
            // as an observable surface on the gateway response (or a FlowFile-attribute readback).
            given().spec(authSpec)
                    .header("X-Forwarded-For", "203.0.113.7, 10.0.0.1")
                    .when()
                    .get("/api/data")
                    .then()
                    .statusCode(200)
                    .body(not(emptyString()));
        }
    }

}
