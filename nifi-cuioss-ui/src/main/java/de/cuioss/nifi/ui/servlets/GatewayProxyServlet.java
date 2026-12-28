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
package de.cuioss.nifi.ui.servlets;

import de.cuioss.http.security.config.SecurityConfiguration;
import de.cuioss.http.security.core.HttpSecurityValidator;
import de.cuioss.http.security.exceptions.UrlSecurityException;
import de.cuioss.http.security.monitoring.SecurityEventCounter;
import de.cuioss.http.security.pipeline.PipelineFactory;
import de.cuioss.nifi.jwt.config.ConfigurationManager;
import de.cuioss.nifi.jwt.util.RequestSecurityConfig;
import de.cuioss.nifi.ui.UILogMessages;
import de.cuioss.nifi.ui.util.ComponentConfigReader;
import de.cuioss.nifi.ui.util.LogSanitizer;
import de.cuioss.tools.logging.CuiLogger;
import jakarta.json.*;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.nifi.web.ClusterRequestException;
import org.apache.nifi.web.NiFiWebConfigurationContext;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Thin proxy servlet for gateway management API calls.
 * Proxies requests to the gateway's embedded Jetty server (which runs
 * on a different port than NiFi).
 *
 * <p>Supports six endpoints:
 * <ul>
 *     <li>{@code GET /gateway/metrics} — proxies to gateway's {@code /metrics}</li>
 *     <li>{@code GET /gateway/health} — proxies to gateway's {@code /health}</li>
 *     <li>{@code GET /gateway/config} — served locally from processor properties</li>
 *     <li>{@code POST /gateway/test} — proxies an arbitrary test request to the gateway</li>
 *     <li>{@code POST /gateway/token-fetch} — proxies an OAuth token request to the IDP</li>
 *     <li>{@code POST /gateway/discover-token-endpoint} — fetches OIDC discovery for token endpoint</li>
 * </ul>
 *
 * <p><strong>Security:</strong> Whitelist-based path validation for GET requests.
 * SSRF protection: the selected component has to be a gateway. A test request only goes to the port of
 * this gateway, and a token request only to the scheme, host and port of one of its issuers.
 *
 * @see <a href="https://github.com/cuioss/nifi-extensions/tree/main/doc/reference/configuration.adoc">Configuration Reference</a>
 */
public class GatewayProxyServlet extends HttpServlet {

    private static final CuiLogger LOGGER = new CuiLogger(GatewayProxyServlet.class);
    private static final JsonWriterFactory JSON_WRITER = Json.createWriterFactory(Map.of());
    private static final JsonReaderFactory JSON_READER = Json.createReaderFactory(Map.of());

    private static final String CONTENT_TYPE_JSON = "application/json";
    static final Set<String> ALLOWED_MANAGEMENT_PATHS = Set.of("/metrics", "/health");
    private static final String CONFIG_PATH = "/config";
    private static final String PROCESSOR_ID_HEADER = "X-Processor-Id";
    /** The class name that NiFi reports for a gateway. This module does not depend on the class itself. */
    private static final String GATEWAY_CLASS = "de.cuioss.nifi.rest.RestApiGatewayProcessor";
    static final String GATEWAY_PORT_PROPERTY = "rest.gateway.listening.port";
    private static final String MAX_REQUEST_SIZE_PROPERTY = "rest.gateway.max.request.size";
    private static final String QUEUE_SIZE_PROPERTY = "rest.gateway.request.queue.size";
    private static final String SSL_CONTEXT_SERVICE_PROPERTY = "rest.gateway.ssl.context.service";
    private static final String LISTENING_HOST_PROPERTY = "rest.gateway.listening.host";
    private static final String HEALTH_ENABLED_PROPERTY = "rest.gateway.management.health.enabled";
    private static final String HEALTH_AUTH_MODE_PROPERTY = "rest.gateway.management.health.auth-mode";
    private static final String HEALTH_REQUIRED_ROLES_PROPERTY = "rest.gateway.management.health.required-roles";
    private static final String HEALTH_REQUIRED_SCOPES_PROPERTY = "rest.gateway.management.health.required-scopes";
    private static final String METRICS_ENABLED_PROPERTY = "rest.gateway.management.metrics.enabled";
    private static final String METRICS_AUTH_MODE_PROPERTY = "rest.gateway.management.metrics.auth-mode";
    private static final String METRICS_REQUIRED_ROLES_PROPERTY = "rest.gateway.management.metrics.required-roles";
    private static final String METRICS_REQUIRED_SCOPES_PROPERTY = "rest.gateway.management.metrics.required-scopes";
    private static final String STATUS_ENABLED_PROPERTY = "rest.gateway.management.status.enabled";
    private static final String STATUS_AUTH_MODE_PROPERTY = "rest.gateway.management.status.auth-mode";
    private static final String STATUS_REQUIRED_ROLES_PROPERTY = "rest.gateway.management.status.required-roles";
    private static final String STATUS_REQUIRED_SCOPES_PROPERTY = "rest.gateway.management.status.required-scopes";
    private static final String ATTACHMENTS_ENABLED_PROPERTY = "rest.gateway.management.attachments.enabled";
    private static final String ATTACHMENTS_AUTH_MODE_PROPERTY = "rest.gateway.management.attachments.auth-mode";
    private static final String ATTACHMENTS_REQUIRED_ROLES_PROPERTY = "rest.gateway.management.attachments.required-roles";
    private static final String ATTACHMENTS_REQUIRED_SCOPES_PROPERTY = "rest.gateway.management.attachments.required-scopes";
    private static final String ATTACHMENTS_HARD_LIMIT_PROPERTY = "rest.gateway.management.attachments.hard-limit";
    private static final String ROUTE_PREFIX = "restapi.";
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);
    /** Maximum request body size: 1 MB — mirrors the sibling JWT servlets' cap. */
    private static final int MAX_REQUEST_BODY_SIZE = 1024 * 1024;
    private static final String TOKEN_FETCH_PATH = "/token-fetch";
    private static final String DISCOVER_TOKEN_ENDPOINT_PATH = "/discover-token-endpoint";
    private static final String KEY_USERNAME = "username";
    @SuppressWarnings("java:S2068") // OAuth 2.0 ROPC grant type per RFC 6749 §4.3, not a credential
    private static final String GRANT_TYPE_ROPC = "password";
    @SuppressWarnings("java:S2068") // References GRANT_TYPE_ROPC — see above
    static final Set<String> ALLOWED_GRANT_TYPES = Set.of(GRANT_TYPE_ROPC, "client_credentials");
    private static final String ISSUER_PROPERTY_SUFFIX = ".issuer";
    private static final String MSG_MISSING_PROCESSOR_ID = "Missing processor ID";
    private static final String MSG_INVALID_JSON = "Invalid JSON request body";
    /** Machine-readable marker so the UI can distinguish "gateway stopped" from other 503s. */
    static final String CODE_GATEWAY_NOT_RUNNING = "GATEWAY_NOT_RUNNING";
    private static final String MSG_GATEWAY_NOT_RUNNING = "Gateway is not running";
    /**
     * Single opaque discovery-failure message. Every discovery failure — transport error or
     * non-OK upstream status — returns this exact string so the endpoint cannot be used to
     * probe which hosts and ports are reachable; the distinguishing detail goes to the log.
     */
    private static final String MSG_OIDC_DISCOVERY_FAILED = "OIDC discovery failed";
    private static final String FALSE_STRING = "false";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_METHODS = "methods";
    private static final String KEY_REQUIRED_ROLES = "requiredRoles";
    private static final String KEY_REQUIRED_SCOPES = "requiredScopes";
    private static final String KEY_AUTH_MODE = "authMode";
    private static final String KEY_BUILT_IN = "builtIn";
    private static final String KEY_ACCESS_TOKEN = "access_token";
    private static final String KEY_EXPIRES_IN = "expires_in";
    private static final String KEY_HEADERS = "headers";
    private static final String CHARSET_UTF8 = "UTF-8";
    private static final String DEFAULT_AUTH_MODE = "local-only,bearer";
    /** Placeholder for the processor ID in fail-secure error logs when it cannot be resolved. */
    private static final String UNKNOWN = "unknown";

    /**
     * Immutable gateway endpoint: the resolved port, its protocol and the checks that the gateway applies
     * to requests, from one authorized read.
     */
    record GatewayEndpoint(int port, String protocol, RequestSecurityConfig requestChecks) {
    }

    /**
     * cui-http security validator, built once with a strict configuration. It checks everything but the
     * path of a test request, which follows the rules of the gateway that receives it.
     * This servlet is a validation/proxy boundary, so it follows the
     * {@code JwksValidationServlet} strict/throw baseline (reject-on-violation),
     * not the rest-processors sanitize-and-fall-through shape.
     */
    private final transient HttpSecurityValidator urlPathValidator;
    /**
     * Shared strict/throw validator for the externally-sourced {@code X-Processor-Id}
     * header (cui-http header-value pipeline plus identifier allow-list).
     */
    private final transient ProcessorIdHeaderValidator processorIdValidator =
            new ProcessorIdHeaderValidator();

    public GatewayProxyServlet() {
        SecurityEventCounter counter = new SecurityEventCounter();
        SecurityConfiguration secConfig = SecurityConfiguration.strict();
        urlPathValidator = PipelineFactory.createUrlPathPipeline(secConfig, counter);
    }

    @Nullable
    private transient NiFiWebConfigurationContext configContext;

    @Override
    public void init() throws ServletException {
        super.init();
        configContext = (NiFiWebConfigurationContext) getServletContext()
                .getAttribute("nifi-web-configuration-context");
    }

    /**
     * Returns the NiFi web configuration context, or throws when it has not been published yet.
     * Every request entry point calls {@link #requireConfigContext} first, so this guard only
     * covers the servlet-lifecycle window before {@link #init()} runs; it keeps the config reads
     * non-null for the {@code @NullMarked} contract without a redundant per-call defensive branch.
     */
    private NiFiWebConfigurationContext requireContext() {
        NiFiWebConfigurationContext ctx = configContext;
        if (ctx == null) {
            throw new IllegalStateException("NiFi web configuration context is unavailable");
        }
        return ctx;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
        try {
            if (!requireConfigContext(resp)) {
                return;
            }
            String pathInfo = req.getPathInfo();

            String processorId = req.getHeader(PROCESSOR_ID_HEADER);
            if (processorId == null || processorId.isBlank()) {
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                        MSG_MISSING_PROCESSOR_ID);
                return;
            }
            if (!processorIdValidator.validate(processorId, resp)) {
                return;
            }

            // Serve /config directly from processor properties
            if (CONFIG_PATH.equals(pathInfo)) {
                var gateway = resolveGateway(processorId, req);
                writeConfigResponse(resp, gateway.properties(), gateway.componentClass());
                return;
            }

            if (pathInfo == null || !ALLOWED_MANAGEMENT_PATHS.contains(pathInfo)) {
                LOGGER.warn(UILogMessages.WARN.GATEWAY_PROXY_PATH_REJECTED,
                        LogSanitizer.forLog(pathInfo));
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                        "Invalid management path");
                return;
            }
            if (!validateUrlSecurity(pathInfo, urlPathValidator, resp)) {
                return;
            }

            GatewayEndpoint endpoint = resolveGatewayEndpoint(processorId, req);
            String gatewayUrl = endpoint.protocol() + "://localhost:" + endpoint.port() + pathInfo;
            GatewayGetResponse gwResp = executeGatewayGet(gatewayUrl, CONTENT_TYPE_JSON);

            resp.setContentType(CONTENT_TYPE_JSON);
            resp.setCharacterEncoding(CHARSET_UTF8);
            resp.setStatus(gwResp.statusCode());
            resp.getOutputStream().write(gwResp.body().getBytes(StandardCharsets.UTF_8));

        } catch (IllegalArgumentException e) {
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        } catch (ClusterRequestException | IllegalStateException e) {
            // Fail-secure: a NiFi cluster-request failure (or unexpected component-state error)
            // while resolving config must not escape as a container 500 page.
            LOGGER.error(e, UILogMessages.ERROR.GATEWAY_PROXY_FAILED, UNKNOWN);
            sendErrorResponse(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "Gateway configuration unavailable");
        } catch (IOException e) {
            handleGatewayIoError(e, req, resp);
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) {
        try {
            if (!requireConfigContext(resp)) {
                return;
            }
            String pathInfo = req.getPathInfo();

            if (TOKEN_FETCH_PATH.equals(pathInfo)) {
                handleTokenFetch(req, resp);
                return;
            }
            if (DISCOVER_TOKEN_ENDPOINT_PATH.equals(pathInfo)) {
                handleDiscoverTokenEndpoint(req, resp);
                return;
            }
            if ("/test".equals(pathInfo)) {
                handleTestRequest(req, resp);
                return;
            }

            LOGGER.warn(UILogMessages.WARN.GATEWAY_PROXY_PATH_REJECTED,
                    LogSanitizer.forLog(pathInfo));
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                    "Invalid path for POST");

        } catch (JsonException e) {
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                    MSG_INVALID_JSON);
        } catch (IllegalArgumentException e) {
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        } catch (ClusterRequestException | IllegalStateException e) {
            // Fail-secure: a NiFi cluster-request failure (or unexpected component-state error)
            // while resolving config must not escape as a container 500 page.
            LOGGER.error(e, UILogMessages.ERROR.GATEWAY_PROXY_FAILED, UNKNOWN);
            sendErrorResponse(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "Gateway configuration unavailable");
        } catch (IOException e) {
            handleGatewayIoError(e, req, resp);
        }
    }

    /**
     * Handles an {@link IOException} from a gateway call. A connection refusal is the
     * expected state while the processor is STOPPED (its embedded server is down), so it
     * is logged once per request as a WARN without stack trace — the UI polls metrics
     * periodically and a full ERROR would spam the log. The response carries
     * {@link #CODE_GATEWAY_NOT_RUNNING} so the UI can show a targeted banner instead of
     * a generic error. Any other I/O failure keeps the previous ERROR + generic 503 shape.
     */
    private void handleGatewayIoError(IOException e, HttpServletRequest req,
            HttpServletResponse resp) {
        String pidHeader = req.getHeader(PROCESSOR_ID_HEADER);
        String processorId = pidHeader != null ? LogSanitizer.forLog(pidHeader) : UNKNOWN;
        if (isConnectionRefused(e)) {
            LOGGER.warn(UILogMessages.WARN.GATEWAY_NOT_RUNNING, processorId);
            sendErrorResponse(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    CODE_GATEWAY_NOT_RUNNING, MSG_GATEWAY_NOT_RUNNING);
        } else {
            LOGGER.error(e, UILogMessages.ERROR.GATEWAY_PROXY_FAILED, processorId);
            sendErrorResponse(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "Gateway unavailable");
        }
    }

    private static boolean isConnectionRefused(Throwable t) {
        while (t != null) {
            if (t instanceof ConnectException) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private void handleTestRequest(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String processorId = req.getHeader(PROCESSOR_ID_HEADER);
        if (processorId == null || processorId.isBlank()) {
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                    MSG_MISSING_PROCESSOR_ID);
            return;
        }
        if (!processorIdValidator.validate(processorId, resp)) {
            return;
        }

        JsonObject testRequest = readLimitedJsonBody(req, resp);
        if (testRequest == null) {
            return;
        }

        String path = testRequest.getString("path", "");
        String method = testRequest.getString("method", "GET");
        String body = testRequest.containsKey("body") && !testRequest.isNull("body")
                ? testRequest.getString("body") : null;

        if (path.isEmpty()) {
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                    "Missing 'path' in test request");
            return;
        }

        GatewayEndpoint endpoint = resolveGatewayEndpoint(processorId, req);
        // The rules of the gateway, not the strict ones: otherwise a path that it accepts could not be tested.
        var gatewayPathValidator = PipelineFactory.createUrlPathPipeline(
                endpoint.requestChecks().toSecurityConfiguration(), new SecurityEventCounter());
        if (!validateUrlSecurity(path, gatewayPathValidator, resp)) {
            return;
        }
        String targetUrl = endpoint.protocol() + "://localhost:" + endpoint.port() + path;

        // SSRF protection
        if (!isGatewayTarget(URI.create(targetUrl), endpoint)) {
            LOGGER.warn(UILogMessages.WARN.SSRF_BLOCKED, LogSanitizer.forLog(targetUrl));
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                    "The path must start with '/'");
            return;
        }

        Map<String, String> headers = extractTestHeaders(testRequest);
        GatewayResponse gatewayResp = executeGatewayRequest(targetUrl, method, headers, body);
        writeTestResponse(resp, gatewayResp);
    }

    private static Map<String, String> extractTestHeaders(JsonObject testRequest) {
        Map<String, String> headers = new HashMap<>();
        if (testRequest.containsKey(KEY_HEADERS) && !testRequest.isNull(KEY_HEADERS)) {
            JsonObject hdrs = testRequest.getJsonObject(KEY_HEADERS);
            for (String key : hdrs.keySet()) {
                headers.put(key, hdrs.getString(key, ""));
            }
        }
        return headers;
    }

    private void writeTestResponse(HttpServletResponse resp, GatewayResponse gatewayResp) throws IOException {
        JsonObjectBuilder result = Json.createObjectBuilder()
                .add("status", gatewayResp.statusCode())
                .add("body", gatewayResp.body());

        JsonObjectBuilder respHeaders = Json.createObjectBuilder();
        gatewayResp.headers().forEach(respHeaders::add);
        result.add(KEY_HEADERS, respHeaders);

        resp.setContentType(CONTENT_TYPE_JSON);
        resp.setCharacterEncoding(CHARSET_UTF8);
        resp.setStatus(HttpServletResponse.SC_OK);

        try (var writer = JSON_WRITER.createWriter(resp.getOutputStream())) {
            writer.writeObject(result.build());
        }
    }

    // -----------------------------------------------------------------------
    // Protected methods — overridable for testing
    // -----------------------------------------------------------------------

    /**
     * Resolves the gateway endpoint (port, protocol and request checks) for a processor from a single
     * component-configuration read. The read is performed on <em>every</em> invocation so the
     * caller's NiFi component permissions are re-checked per request — nothing is cached, because
     * a cache hit would serve one user's resolved endpoint to another user who may hold no
     * permission on the processor.
     *
     * @param processorId the NiFi processor UUID
     * @param request     the current HTTP servlet request (for authentication context)
     * @return the resolved gateway endpoint
     * @throws IllegalArgumentException if the component is not a gateway
     * @throws IOException if unable to fetch component config
     */
    protected GatewayEndpoint resolveGatewayEndpoint(String processorId, HttpServletRequest request)
            throws IOException {
        Map<String, String> properties = resolveGateway(processorId, request).properties();

        String portStr = properties.get(GATEWAY_PORT_PROPERTY);
        if (portStr == null) {
            throw new IllegalArgumentException(
                    "Gateway port not configured for " + processorId);
        }
        int port = Integer.parseInt(portStr);

        // Protocol is HTTPS when an SSL Context Service is configured.
        String sslCs = properties.get(SSL_CONTEXT_SERVICE_PROPERTY);
        String protocol = (sslCs != null && !sslCs.isBlank()) ? "https" : "http";

        return new GatewayEndpoint(port, protocol, RequestSecurityConfig.from(properties::get));
    }

    /**
     * Reads the configuration of the selected gateway and refuses every other component.
     * <p>
     * The properties of the gateway decide which servers this servlet sends requests to. A component of
     * any type can have properties with the same names, so without this check whoever may change any
     * component could choose the target.
     *
     * @param processorId the NiFi processor UUID
     * @param request     the current HTTP servlet request (for authentication context)
     * @return the configuration of the gateway
     * @throws IllegalArgumentException if the component is not a gateway
     * @throws IOException if unable to fetch component config
     */
    private ComponentConfigReader.ComponentConfig resolveGateway(String processorId,
            HttpServletRequest request) throws IOException {
        var component = resolveComponentConfig(processorId, request);
        if (!GATEWAY_CLASS.equals(component.componentClass())) {
            LOGGER.warn(UILogMessages.WARN.COMPONENT_IS_NO_GATEWAY, processorId, component.componentClass());
            throw new IllegalArgumentException(
                    "Component " + processorId + " is not a RestApiGatewayProcessor");
        }
        return component;
    }

    /**
     * Resolves full component configuration (type, class, properties) for the given processor ID.
     *
     * @param processorId the NiFi processor UUID
     * @param request     the current HTTP servlet request (for authentication context)
     * @return the component configuration
     * @throws IOException if unable to fetch component config
     */
    protected ComponentConfigReader.ComponentConfig resolveComponentConfig(String processorId,
            HttpServletRequest request) throws IOException {
        var reader = new ComponentConfigReader(requireContext());
        return reader.getComponentConfig(processorId, request);
    }

    /**
     * Executes a GET request to the gateway management API.
     * Authentication is handled transparently via loopback bypass (requests
     * originate from localhost).
     *
     * @param url    full gateway URL
     * @param accept Accept header value
     * @return gateway response with status code and body
     * @throws IOException on communication error
     */
    protected GatewayGetResponse executeGatewayGet(String url, String accept)
            throws IOException {
        try {
            HttpClient client = ComponentConfigReader.buildHttpClient();

            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(HTTP_TIMEOUT)
                    .GET();
            if (!accept.isBlank()) {
                builder.header("Accept", accept);
            }

            HttpResponse<String> response = client.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString());
            return new GatewayGetResponse(response.statusCode(), response.body());

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Gateway request interrupted", e);
        }
    }

    /**
     * Executes an arbitrary request to the gateway (used for /test endpoint).
     *
     * @param url     full gateway URL
     * @param method  HTTP method
     * @param headers request headers
     * @param body    request body (may be null)
     * @return wrapped gateway response
     * @throws IOException on communication error
     */
    protected GatewayResponse executeGatewayRequest(String url, String method,
            Map<String, String> headers, @Nullable String body) throws IOException {
        try {
            HttpClient client = ComponentConfigReader.buildHttpClient();

            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(HTTP_TIMEOUT);

            HttpRequest.BodyPublisher bodyPublisher = body != null
                    ? HttpRequest.BodyPublishers.ofString(body)
                    : HttpRequest.BodyPublishers.noBody();
            builder.method(method, bodyPublisher);

            headers.forEach(builder::header);

            HttpResponse<String> response = client.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString());

            Map<String, String> responseHeaders = new HashMap<>();
            response.headers().map().forEach((key, values) -> {
                if (!values.isEmpty()) {
                    responseHeaders.put(key, values.getFirst());
                }
            });

            return new GatewayResponse(response.statusCode(),
                    response.body(), responseHeaders);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Gateway request interrupted", e);
        }
    }

    /**
     * Executes an HTTP request to an IDP endpoint (token fetch or OIDC discovery).
     * Overridable for testing.
     *
     * @param url         the IDP endpoint URL
     * @param method      HTTP method (GET or POST)
     * @param contentType Content-Type header (may be null for GET)
     * @param body        request body (may be null)
     * @return the IDP response
     * @throws IOException on communication error
     */
    protected IdpResponse executeIdpRequest(String url, String method,
            @Nullable String contentType, @Nullable String body) throws IOException {
        try {
            HttpClient client = ComponentConfigReader.buildHttpClient();

            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(HTTP_TIMEOUT);

            if ("POST".equals(method) && body != null) {
                builder.method("POST", HttpRequest.BodyPublishers.ofString(body));
            } else {
                builder.GET();
            }
            if (contentType != null) {
                builder.header("Content-Type", contentType);
            }
            builder.header("Accept", CONTENT_TYPE_JSON);

            HttpResponse<String> response = client.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString());
            return new IdpResponse(response.statusCode(), response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("IDP request interrupted", e);
        }
    }

    // -----------------------------------------------------------------------
    // Token fetch and OIDC discovery handlers
    // -----------------------------------------------------------------------

    private void handleTokenFetch(HttpServletRequest req, HttpServletResponse resp) {
        try {
            String processorId = req.getHeader(PROCESSOR_ID_HEADER);
            if (processorId == null || processorId.isBlank()) {
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                        MSG_MISSING_PROCESSOR_ID);
                return;
            }
            if (!processorIdValidator.validate(processorId, resp)) {
                return;
            }

            JsonObject requestBody = readLimitedJsonBody(req, resp);
            if (requestBody == null) {
                return;
            }

            String tokenEndpointUrl = requestBody.getString("tokenEndpointUrl", "");
            String grantType = requestBody.getString("grantType", "");
            String clientId = requestBody.getString("clientId", "");
            String clientSecret = requestBody.getString("clientSecret", "");
            String scope = requestBody.getString("scope", "openid");

            if (tokenEndpointUrl.isBlank() || clientId.isBlank()) {
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                        "Missing required fields: tokenEndpointUrl, clientId");
                return;
            }
            if (!validateUrlSecurity(tokenEndpointUrl, urlPathValidator, resp)) {
                return;
            }

            if (!ALLOWED_GRANT_TYPES.contains(grantType)) {
                LOGGER.warn(UILogMessages.WARN.GATEWAY_INVALID_GRANT_TYPE, LogSanitizer.forLog(grantType));
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                        "Invalid grant type. Allowed: password, client_credentials");
                return;
            }

            if (GRANT_TYPE_ROPC.equals(grantType)
                    && requestBody.getString(KEY_USERNAME, "").isBlank()) {
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                        "Missing required field for password grant: username");
                return;
            }

            // SSRF protection, and the secrets of the request must only go to the identity provider
            if (!isAllowedAddress(tokenEndpointUrl, resolveAllowedOrigins(processorId, req))) {
                LOGGER.warn(UILogMessages.WARN.GATEWAY_TOKEN_FETCH_SSRF_BLOCKED,
                        LogSanitizer.forLog(tokenEndpointUrl));
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                        "The token endpoint must have the scheme, host and port of a configured issuer");
                return;
            }

            String formBody = buildTokenFormBody(requestBody, grantType,
                    clientId, clientSecret, scope);

            IdpResponse idpResp = executeIdpRequest(tokenEndpointUrl, "POST",
                    "application/x-www-form-urlencoded", formBody);

            JsonObjectBuilder result = Json.createObjectBuilder()
                    .add("idpStatus", idpResp.statusCode());
            parseTokenResponse(idpResp, result);

            writeJsonResponse(resp, HttpServletResponse.SC_OK, result.build());
        } catch (JsonException e) {
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                    MSG_INVALID_JSON);
        } catch (IOException e) {
            LOGGER.error(e, UILogMessages.ERROR.GATEWAY_TOKEN_FETCH_FAILED, e.getMessage());
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_GATEWAY,
                    "Token fetch failed");
        }
    }

    private void handleDiscoverTokenEndpoint(HttpServletRequest req,
            HttpServletResponse resp) {
        try {
            String processorId = req.getHeader(PROCESSOR_ID_HEADER);
            if (processorId == null || processorId.isBlank()) {
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                        MSG_MISSING_PROCESSOR_ID);
                return;
            }
            if (!processorIdValidator.validate(processorId, resp)) {
                return;
            }

            JsonObject requestBody = readLimitedJsonBody(req, resp);
            if (requestBody == null) {
                return;
            }

            String issuerUrl = requestBody.getString("issuerUrl", "");
            if (issuerUrl.isBlank()) {
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                        "Missing required field: issuerUrl");
                return;
            }
            if (!validateUrlSecurity(issuerUrl, urlPathValidator, resp)) {
                return;
            }

            // SSRF protection
            if (!isAllowedAddress(issuerUrl, resolveAllowedOrigins(processorId, req))) {
                LOGGER.warn(UILogMessages.WARN.GATEWAY_TOKEN_FETCH_SSRF_BLOCKED, LogSanitizer.forLog(issuerUrl));
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                        "The issuer must have the scheme, host and port of a configured issuer");
                return;
            }

            // Normalize issuer URL and build well-known endpoint
            String normalizedIssuer = issuerUrl.endsWith("/")
                    ? issuerUrl.substring(0, issuerUrl.length() - 1) : issuerUrl;
            String discoveryUrl = normalizedIssuer
                    + "/.well-known/openid-configuration";

            IdpResponse idpResp = executeIdpRequest(discoveryUrl, "GET",
                    null, null);

            if (idpResp.statusCode() != 200) {
                // The upstream status stays in the log only — echoing it lets a caller use this
                // endpoint as a port scanner by distinguishing connection-refused from 404 from 401.
                LOGGER.warn(UILogMessages.WARN.GATEWAY_OIDC_DISCOVERY_STATUS,
                        LogSanitizer.forLog(discoveryUrl), idpResp.statusCode());
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_GATEWAY,
                        MSG_OIDC_DISCOVERY_FAILED);
                return;
            }

            try (var jsonReader = JSON_READER.createReader(
                         new StringReader(idpResp.body()))) {
                JsonObject discoveryDoc = jsonReader.readObject();
                String tokenEndpoint = discoveryDoc.getString(
                        "token_endpoint", "");
                if (tokenEndpoint.isBlank()) {
                    sendErrorResponse(resp, HttpServletResponse.SC_BAD_GATEWAY,
                            "No token_endpoint in discovery document");
                    return;
                }

                JsonObject result = Json.createObjectBuilder()
                        .add("tokenEndpoint", tokenEndpoint)
                        .build();
                writeJsonResponse(resp, HttpServletResponse.SC_OK, result);
            }
        } catch (JsonException e) {
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                    MSG_INVALID_JSON);
        } catch (IOException e) {
            LOGGER.error(e, UILogMessages.ERROR.GATEWAY_OIDC_DISCOVERY_FAILED,
                    e.getMessage());
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_GATEWAY,
                    MSG_OIDC_DISCOVERY_FAILED);
        }
    }

    /**
     * Builds the URL-encoded form body for the token request.
     */
    private static String buildTokenFormBody(JsonObject requestBody, String grantType,
            String clientId, String clientSecret, String scope) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("grant_type", grantType);
        params.put("client_id", clientId);
        if (!clientSecret.isBlank()) {
            params.put("client_secret", clientSecret);
        }
        if (GRANT_TYPE_ROPC.equals(grantType)) {
            params.put(KEY_USERNAME, requestBody.getString(KEY_USERNAME, ""));
            params.put(GRANT_TYPE_ROPC, requestBody.getString(GRANT_TYPE_ROPC, ""));
        }
        if (!scope.isBlank()) {
            params.put("scope", scope);
        }
        return params.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                        + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    /**
     * Parses the IDP token response and adds fields to the result builder.
     */
    private static void parseTokenResponse(IdpResponse idpResp, JsonObjectBuilder result) {
        if (idpResp.statusCode() == 200) {
            try (var jsonReader = JSON_READER.createReader(
                         new StringReader(idpResp.body()))) {
                JsonObject tokenResponse = jsonReader.readObject();
                if (tokenResponse.containsKey(KEY_ACCESS_TOKEN)) {
                    result.add(KEY_ACCESS_TOKEN,
                            tokenResponse.getString(KEY_ACCESS_TOKEN));
                }
                if (tokenResponse.containsKey(KEY_EXPIRES_IN)) {
                    result.add(KEY_EXPIRES_IN,
                            tokenResponse.getInt(KEY_EXPIRES_IN));
                }
            }
        } else {
            result.add("error",
                    "Token request failed (HTTP " + idpResp.statusCode() + ")");
        }
    }

    /**
     * Resolves where token requests may go: exactly to the scheme, host and port of the
     * {@code issuer.*.issuer} URLs configured on the linked controller service.
     *
     * <p>The set starts empty and is deny-by-default — an empty result rejects every candidate
     * through {@link #isAllowedAddress}, it is never treated as allow-all. Loopback is
     * reachable only when a configured issuer URL is itself a loopback URL; there is no
     * unconditional localhost seed, because that seed let any caller reach every service bound to
     * the NiFi host's loopback interface.
     */
    Set<Origin> resolveAllowedOrigins(String processorId,
            HttpServletRequest request) throws IOException {
        Set<Origin> origins = new HashSet<>();

        try {
            Map<String, String> processorProps = resolveGateway(processorId, request).properties();

            // Find CS reference property
            String csId = null;
            for (String key : ComponentConfigReader.CONTROLLER_SERVICE_PROPERTY_KEYS) {
                String value = processorProps.get(key);
                if (value != null && !value.isBlank()) {
                    csId = value;
                    break;
                }
            }

            if (csId != null) {
                Map<String, String> csProps =
                        resolveControllerServiceProperties(csId, request);
                for (Map.Entry<String, String> entry : csProps.entrySet()) {
                    if (entry.getKey().endsWith(ISSUER_PROPERTY_SUFFIX)
                            && entry.getValue() != null
                            && !entry.getValue().isBlank()) {
                        addOrigin(entry.getValue(), origins);
                    }
                }
            }
        } catch (IOException e) {
            LOGGER.warn(e, UILogMessages.WARN.ISSUER_HOST_RESOLUTION_FAILED,
                    e.getMessage());
        }

        return origins;
    }

    /**
     * Resolves controller service properties for the given CS ID.
     * Overridable for testing.
     */
    protected Map<String, String> resolveControllerServiceProperties(
            String csId, HttpServletRequest request) {
        var reader = new ComponentConfigReader(requireContext());
        return reader.getControllerServicePropertiesViaRest(csId, request);
    }

    private static void addOrigin(String issuer, Set<Origin> origins) {
        try {
            Origin.of(URI.create(issuer)).ifPresent(origins::add);
        } catch (IllegalArgumentException e) {
            LOGGER.warn(UILogMessages.WARN.MALFORMED_ISSUER_URL,
                    LogSanitizer.forLog(issuer));
        }
    }

    static boolean isAllowedAddress(String address, Set<Origin> allowedOrigins) {
        try {
            return Origin.of(URI.create(address)).filter(allowedOrigins::contains).isPresent();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * The scheme, host and port of an address. They decide which server gets a request, and whether it
     * is encrypted. Different spellings of the same address are equal: upper case does not matter, and a
     * missing port is the default port of the scheme.
     */
    record Origin(String scheme, String host, int port) {

        private static final Map<String, Integer> DEFAULT_PORTS = Map.of("http", 80, "https", 443);

        /**
         * @param address any address
         * @return its origin, or empty if it is not an absolute http or https address
         */
        static Optional<Origin> of(URI address) {
            if (address.getScheme() == null || address.getHost() == null) {
                return Optional.empty();
            }
            String scheme = address.getScheme().toLowerCase(Locale.ROOT);
            Integer defaultPort = DEFAULT_PORTS.get(scheme);
            if (defaultPort == null) {
                return Optional.empty();
            }
            int port = address.getPort() == -1 ? defaultPort : address.getPort();
            return Optional.of(new Origin(scheme, address.getHost().toLowerCase(Locale.ROOT), port));
        }
    }

    // -----------------------------------------------------------------------
    // Internal
    // -----------------------------------------------------------------------

    /** IDP response wrapper (token endpoint or OIDC discovery). */
    record IdpResponse(int statusCode, String body) {
    }

    /** Gateway GET response wrapper (status code + body). */
    record GatewayGetResponse(int statusCode, String body) {
    }

    /** Gateway response wrapper for the /test endpoint. */
    record GatewayResponse(int statusCode, String body, Map<String, String> headers) {
    }

    /**
     * Safely parses a property value as an integer, falling back to a default
     * when the value is null, blank, or not a valid number.
     */
    private static int safeParseInt(Map<String, String> props, String key, int defaultValue) {
        String value = props.get(key);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            LOGGER.warn(UILogMessages.WARN.INVALID_NUMERIC_PROPERTY, key, value, defaultValue);
            return defaultValue;
        }
    }

    /**
     * Builds and writes the /config JSON response from processor properties,
     * merging in any routes from the external configuration file.
     */
    private void writeConfigResponse(HttpServletResponse resp, Map<String, String> props,
            String componentClass) throws IOException {
        JsonObjectBuilder root = Json.createObjectBuilder();
        root.add("component", componentClass);
        root.add("port", safeParseInt(props, GATEWAY_PORT_PROPERTY, 9443));
        root.add("maxRequestBodySize", safeParseInt(props, MAX_REQUEST_SIZE_PROPERTY, 1048576));
        root.add("queueSize", safeParseInt(props, QUEUE_SIZE_PROPERTY, 50));
        root.add("ssl", props.get(SSL_CONTEXT_SERVICE_PROPERTY) != null
                && !props.get(SSL_CONTEXT_SERVICE_PROPERTY).isBlank());

        // Listening host
        String host = props.get(LISTENING_HOST_PROPERTY);
        if (host != null && !host.isBlank()) {
            root.add("listeningHost", host);
        }

        root.add("attachmentsHardLimit", safeParseInt(props, ATTACHMENTS_HARD_LIMIT_PROPERTY, 20));
        root.add("managementEndpoints", buildManagementEndpointsArray(props));

        // Merge external config routes with NiFi processor routes
        Map<String, String> externalRouteProps = loadExternalRouteProperties();
        root.add("externalConfigLoaded", !externalRouteProps.isEmpty());
        root.add("routes", buildMergedRoutesArray(externalRouteProps, props));

        resp.setContentType(CONTENT_TYPE_JSON);
        resp.setCharacterEncoding(CHARSET_UTF8);
        resp.setStatus(HttpServletResponse.SC_OK);
        try (var writer = JSON_WRITER.createWriter(resp.getOutputStream())) {
            writer.writeObject(root.build());
        }
    }

    /**
     * Loads route properties ({@code restapi.*}) from the external configuration file.
     */
    protected Map<String, String> loadExternalRouteProperties() {
        var configManager = createConfigurationManager();
        if (!configManager.isConfigurationLoaded()) {
            return Map.of();
        }
        Map<String, String> routeProps = new HashMap<>();
        for (Map.Entry<String, String> entry : configManager.getStaticProperties().entrySet()) {
            if (entry.getKey().startsWith(ROUTE_PREFIX)) {
                routeProps.put(entry.getKey(), entry.getValue());
            }
        }
        return routeProps;
    }

    /**
     * Creates a ConfigurationManager instance. Overridable for testing.
     */
    protected ConfigurationManager createConfigurationManager() {
        return new ConfigurationManager();
    }

    /**
     * Builds a merged routes array from external config and NiFi processor properties.
     * Routes present in both sources get source "both"; NiFi properties override external values.
     */
    static JsonArrayBuilder buildMergedRoutesArray(Map<String, String> externalProps,
            Map<String, String> nifiProps) {
        Set<String> externalRouteNames = extractRouteNames(externalProps);
        Set<String> nifiRouteNames = extractRouteNames(nifiProps);

        // Merge: NiFi props override external props for the same key
        Map<String, String> mergedProps = new HashMap<>(externalProps);
        mergedProps.putAll(nifiProps);

        JsonArrayBuilder routesArray = Json.createArrayBuilder();
        Map<String, Map<String, String>> routeGroups = groupRouteProperties(mergedProps);

        for (Map.Entry<String, Map<String, String>> routeEntry : routeGroups.entrySet()) {
            String routeName = routeEntry.getKey();
            Map<String, String> routeProps = routeEntry.getValue();
            String path = routeProps.get("path");
            if (path == null || path.isBlank()) {
                continue;
            }

            // Determine source
            boolean inExternal = externalRouteNames.contains(routeName);
            boolean inNifi = nifiRouteNames.contains(routeName);
            String source;
            if (inExternal && inNifi) {
                source = "both";
            } else if (inExternal) {
                source = "external";
            } else {
                source = "nifi";
            }

            JsonObjectBuilder routeObj = buildRouteObject(routeName, routeProps);
            routeObj.add("source", source);
            routesArray.add(routeObj);
        }
        return routesArray;
    }

    private static Set<String> extractRouteNames(Map<String, String> props) {
        Set<String> names = new HashSet<>();
        for (String key : props.keySet()) {
            if (key.startsWith(ROUTE_PREFIX)) {
                String remainder = key.substring(ROUTE_PREFIX.length());
                int dot = remainder.indexOf('.');
                if (dot > 0) {
                    names.add(remainder.substring(0, dot));
                }
            }
        }
        return names;
    }

    private static Map<String, Map<String, String>> groupRouteProperties(Map<String, String> props) {
        Map<String, Map<String, String>> routeGroups = new HashMap<>();
        for (Map.Entry<String, String> entry : props.entrySet()) {
            if (entry.getKey().startsWith(ROUTE_PREFIX)) {
                String remainder = entry.getKey().substring(ROUTE_PREFIX.length());
                int dot = remainder.indexOf('.');
                if (dot > 0) {
                    String routeName = remainder.substring(0, dot);
                    String subKey = remainder.substring(dot + 1);
                    routeGroups.computeIfAbsent(routeName, k -> new HashMap<>())
                            .put(subKey, entry.getValue());
                }
            }
        }
        return routeGroups;
    }

    private static JsonObjectBuilder buildRouteObject(String routeName, Map<String, String> routeProps) {
        JsonObjectBuilder routeObj = Json.createObjectBuilder();
        routeObj.add("name", routeName);
        routeObj.add("path", routeProps.get("path"));
        routeObj.add(KEY_ENABLED, !FALSE_STRING.equalsIgnoreCase(
                routeProps.getOrDefault(KEY_ENABLED, "true")));
        routeObj.add(KEY_METHODS, buildStringArray(routeProps.get(KEY_METHODS)));
        routeObj.add(KEY_REQUIRED_ROLES, buildStringArray(routeProps.get("required-roles")));
        routeObj.add(KEY_REQUIRED_SCOPES, buildStringArray(routeProps.get("required-scopes")));
        addNonBlankString(routeObj, "schema", routeProps.get("schema"));
        addSuccessOutcome(routeObj, routeName, routeProps);
        routeObj.add("createFlowFile", !FALSE_STRING.equalsIgnoreCase(
                routeProps.getOrDefault("create-flowfile", "true")));
        routeObj.add(KEY_AUTH_MODE, routeProps.getOrDefault("auth-mode", "bearer"));
        addOptionalInt(routeObj, "maxRequestSize", routeProps.get("max-request-size"));
        routeObj.add("trackingMode", routeProps.getOrDefault("tracking-mode", "none"));
        addOptionalInt(routeObj, "attachmentsMinCount", routeProps.get("attachments-min-count"));
        addOptionalInt(routeObj, "attachmentsMaxCount", routeProps.get("attachments-max-count"));
        // Emit the persisted attachments timeout so the client loads the real value instead of
        // overwriting it with the form default (which silently dropped a non-default timeout).
        addNonBlankString(routeObj, "attachmentsTimeout", routeProps.get("attachments-timeout"));
        return routeObj;
    }

    private static void addSuccessOutcome(JsonObjectBuilder routeObj, String routeName,
            Map<String, String> routeProps) {
        String successOutcome = routeProps.get("success-outcome");
        if (successOutcome != null && !successOutcome.isBlank()) {
            routeObj.add("successOutcome", successOutcome);
        } else if (!FALSE_STRING.equalsIgnoreCase(routeProps.getOrDefault("create-flowfile", "true"))) {
            routeObj.add("successOutcome", routeName);
        }
    }

    private static void addNonBlankString(JsonObjectBuilder obj, String key, @Nullable String value) {
        if (value != null && !value.isBlank()) {
            obj.add(key, value);
        }
    }

    private static void addOptionalInt(JsonObjectBuilder obj, String key, @Nullable String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        try {
            obj.add(key, Integer.parseInt(value.strip()));
        } catch (NumberFormatException e) {
            LOGGER.warn(UILogMessages.WARN.IGNORED_NUMERIC_PROPERTY, key, value);
        }
    }

    /**
     * Null-safe property lookup. Returns the default when the value is null or absent.
     * {@code Map.getOrDefault} returns null when the key exists with a null value;
     * Jakarta JSON's {@code JsonObjectBuilder.add(String, null)} throws NPE.
     */
    private static String prop(Map<String, String> props, String key, String defaultValue) {
        String value = props.get(key);
        return value != null ? value : defaultValue;
    }

    private record MgmtPropertyKeys(String enabled, String authMode, String roles, String scopes) {
    }

    private static JsonArrayBuilder buildManagementEndpointsArray(Map<String, String> props) {
        JsonArrayBuilder mgmtArray = Json.createArrayBuilder();
        mgmtArray.add(buildManagementEndpoint("health", "/health", "GET", props,
                new MgmtPropertyKeys(HEALTH_ENABLED_PROPERTY, HEALTH_AUTH_MODE_PROPERTY,
                        HEALTH_REQUIRED_ROLES_PROPERTY, HEALTH_REQUIRED_SCOPES_PROPERTY)));
        mgmtArray.add(buildManagementEndpoint("metrics", "/metrics", "GET", props,
                new MgmtPropertyKeys(METRICS_ENABLED_PROPERTY, METRICS_AUTH_MODE_PROPERTY,
                        METRICS_REQUIRED_ROLES_PROPERTY, METRICS_REQUIRED_SCOPES_PROPERTY)));
        mgmtArray.add(buildManagementEndpoint("status", "/status/{traceId}", "GET", props,
                new MgmtPropertyKeys(STATUS_ENABLED_PROPERTY, STATUS_AUTH_MODE_PROPERTY,
                        STATUS_REQUIRED_ROLES_PROPERTY, STATUS_REQUIRED_SCOPES_PROPERTY)));
        mgmtArray.add(buildManagementEndpoint("attachments", "/attachments/{parentTraceId}", "POST", props,
                new MgmtPropertyKeys(ATTACHMENTS_ENABLED_PROPERTY, ATTACHMENTS_AUTH_MODE_PROPERTY,
                        ATTACHMENTS_REQUIRED_ROLES_PROPERTY, ATTACHMENTS_REQUIRED_SCOPES_PROPERTY)));
        return mgmtArray;
    }

    private static JsonObjectBuilder buildManagementEndpoint(String name, String path, String method,
            Map<String, String> props, MgmtPropertyKeys keys) {
        JsonObjectBuilder endpoint = Json.createObjectBuilder();
        endpoint.add("name", name);
        endpoint.add("path", path);
        endpoint.add(KEY_METHODS, Json.createArrayBuilder().add(method));
        endpoint.add(KEY_ENABLED, !FALSE_STRING.equalsIgnoreCase(prop(props, keys.enabled(), "true")));
        endpoint.add(KEY_AUTH_MODE, prop(props, keys.authMode(), DEFAULT_AUTH_MODE));
        endpoint.add(KEY_REQUIRED_ROLES, prop(props, keys.roles(), ""));
        endpoint.add(KEY_REQUIRED_SCOPES, prop(props, keys.scopes(), ""));
        endpoint.add(KEY_BUILT_IN, true);
        return endpoint;
    }

    private static JsonArrayBuilder buildStringArray(@Nullable String commaSeparated) {
        JsonArrayBuilder array = Json.createArrayBuilder();
        if (commaSeparated != null && !commaSeparated.isBlank()) {
            for (String item : commaSeparated.split(",")) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) {
                    array.add(trimmed);
                }
            }
        }
        return array;
    }

    /**
     * Checks that a test request goes to the gateway of the selected processor. The path is the text of
     * the user. If it does not start with a slash, it can change the host or the port of the address:
     * {@code localhost:9443} becomes another target with {@code @other-host/} and with {@code 0/}.
     *
     * @param target   the complete address of the test request
     * @param endpoint the gateway of the selected processor
     * @return {@code true} if host and port are those of the gateway
     */
    private static boolean isGatewayTarget(URI target, GatewayEndpoint endpoint) {
        return ("localhost:" + endpoint.port()).equals(target.getRawAuthority());
    }

    private void writeJsonResponse(HttpServletResponse resp, int status, JsonObject json) {
        try {
            resp.setStatus(status);
            resp.setContentType(CONTENT_TYPE_JSON);
            resp.setCharacterEncoding(CHARSET_UTF8);
            try (var writer = JSON_WRITER.createWriter(resp.getOutputStream())) {
                writer.writeObject(json);
            }
        } catch (IOException e) {
            LOGGER.warn(UILogMessages.WARN.FAILED_WRITE_JSON_RESPONSE,
                    status, e.getMessage());
        }
    }

    /**
     * Validates an externally-sourced URL or path value through the cui-http
     * URL/path security pipeline. On violation, rejects with HTTP 400 and a
     * {@code WARN} log entry, mirroring {@code JwksValidationServlet}.
     *
     * @param value     the URL or path value to validate
     * @param validator the pipeline to use
     * @param resp      the response to write a 400 error to on violation
     * @return {@code true} when the value is safe, {@code false} when rejected
     */
    private boolean validateUrlSecurity(String value, HttpSecurityValidator validator,
            HttpServletResponse resp) {
        try {
            validator.validate(value);
            return true;
        } catch (UrlSecurityException e) {
            LOGGER.warn(UILogMessages.WARN.URL_SECURITY_VIOLATION, LogSanitizer.forLog(value), e.getFailureType());
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                    "Invalid URL: " + e.getFailureType().getDescription());
            return false;
        }
    }

    /**
     * Reads the JSON request body with a 1 MB size cap, mirroring the sibling JWT servlets.
     * Reads at most {@code MAX+1} bytes instead of trusting {@code Content-Length} — with chunked
     * transfer encoding {@code getContentLength()} is -1, which would bypass the limit.
     *
     * @return the parsed JSON object, or {@code null} when the body exceeds the cap (a 413 error
     *         has already been written to {@code resp}) or is not well-formed JSON (a 400 error
     *         has already been written); callers MUST return early on a {@code null} result
     * @throws IOException if reading the request stream fails
     */
    @Nullable
    private JsonObject readLimitedJsonBody(HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        byte[] body = req.getInputStream().readNBytes(MAX_REQUEST_BODY_SIZE + 1);
        if (body.length > MAX_REQUEST_BODY_SIZE) {
            sendErrorResponse(resp, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                    "Request body too large");
            return null;
        }
        try (JsonReader reader = JSON_READER.createReader(new ByteArrayInputStream(body))) {
            return reader.readObject();
        } catch (JsonException e) {
            // A malformed body throws the unchecked JsonException; honour the JSON error
            // contract with a clean 400 rather than letting it propagate to a container 500.
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST,
                    MSG_INVALID_JSON + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Verifies the NiFi web configuration context is available. When the
     * {@code nifi-web-configuration-context} servlet attribute is missing the context is
     * {@code null}; every gateway operation needs it, so respond with a uniform JSON 503 instead
     * of letting the first config lookup NPE into a container 500 page.
     *
     * @return {@code true} when the context is present, {@code false} (and a 503 written) otherwise
     */
    private boolean requireConfigContext(HttpServletResponse resp) {
        if (configContext == null) {
            LOGGER.debug("NiFi web configuration context is unavailable — cannot serve gateway request");
            sendErrorResponse(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "NiFi configuration context unavailable");
            return false;
        }
        return true;
    }

    private void sendErrorResponse(HttpServletResponse resp, int status, String message) {
        sendErrorResponse(resp, status, null, message);
    }

    private void sendErrorResponse(HttpServletResponse resp, int status, @Nullable String code,
            String message) {
        try {
            resp.setStatus(status);
            resp.setContentType(CONTENT_TYPE_JSON);
            resp.setCharacterEncoding(CHARSET_UTF8);

            var builder = Json.createObjectBuilder()
                    .add("error", message);
            if (code != null) {
                builder.add("code", code);
            }

            try (var writer = JSON_WRITER.createWriter(resp.getOutputStream())) {
                writer.writeObject(builder.build());
            }
        } catch (IOException e) {
            LOGGER.warn(UILogMessages.WARN.FAILED_SEND_ERROR_RESPONSE, status, e.getMessage());
        }
    }
}
