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
package de.cuioss.nifi.rest.handler;

import de.cuioss.http.security.config.SecurityConfiguration;
import de.cuioss.http.security.core.UrlSecurityFailureType;
import de.cuioss.http.security.monitoring.SecurityEventCounter;
import de.cuioss.nifi.jwt.test.TestJwtIssuerConfigService;
import de.cuioss.nifi.jwt.util.ForwardedRequestResolver;
import de.cuioss.nifi.rest.RestApiLogMessages;
import de.cuioss.nifi.rest.config.AuthMode;
import de.cuioss.nifi.rest.config.RouteConfiguration;
import de.cuioss.nifi.rest.handler.GatewaySecurityEvents.EventType;
import de.cuioss.nifi.rest.test.LoopbackServer;
import de.cuioss.test.generator.Generators;
import de.cuioss.test.generator.TypedGenerator;
import de.cuioss.test.generator.junit.EnableGeneratorController;
import de.cuioss.test.generator.junit.parameterized.TypeGeneratorSource;
import de.cuioss.test.juli.LogAsserts;
import de.cuioss.test.juli.TestLogLevel;
import de.cuioss.test.juli.junit5.EnableTestLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which names and values of a query reach the flow, and which queries the gateway refuses.
 * <p>
 * All tests go through a running server. The server decodes a query as well, so only this shows that a
 * value is decoded once.
 */
@DisplayName("Query Parameters")
@EnableGeneratorController
@EnableTestLogger
class QueryParametersTest {

    private static final String PATH = "/api/cars";
    private static final int MAX_REQUEST_SIZE = 1024;
    private static final int TIMEOUT_MILLIS = 30_000;

    private final LinkedBlockingQueue<HttpRequestContainer> received = new LinkedBlockingQueue<>(50);
    private final SecurityEventCounter refusals = new SecurityEventCounter();
    private GatewayRequestHandler gateway;
    private LoopbackServer server;

    @BeforeEach
    void startGateway() throws Exception {
        var events = new GatewaySecurityEvents();
        var route = RouteConfiguration.builder().name("cars").path(PATH).method("GET")
                .authModes(EnumSet.of(AuthMode.NONE)).build();
        gateway = new GatewayRequestHandler(
                List.of(new ApiRouteHandler(route, received, MAX_REQUEST_SIZE, null, events)),
                new TestJwtIssuerConfigService(), MAX_REQUEST_SIZE,
                RequestChecks.create(SecurityConfiguration.strict(), refusals), events,
                ForwardedRequestResolver.secureDefault(), false);
        server = LoopbackServer.start(gateway);
    }

    @AfterEach
    void stopGateway() throws Exception {
        server.close();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "hello%20world               | hello world",
            "hello+world                 | hello world",
            "K%C3%B6ln                   | Köln",
            "5%20%E2%82%AC               | 5 €",
            "%F0%9F%9A%97                | 🚗",
            "C%2B%2B                     | C++",
            "2026-12-25T10:00:00%2B02:00 | 2026-12-25T10:00:00+02:00",
            "100%25                      | 100%",
            "%22x%22                     | \"x\"",
            "%3Cb%3E                     | <b>",
            "C%3A%5Ctemp                 | C:\\temp",
            "https%3A%2F%2Fexample.com%2F%3Fq%3Da%26b%3Dc | https://example.com/?q=a&b=c",
            "a%26b%3Dc                   | a&b=c",
            "a=b                         | a=b",
            "x%09y                       | x\ty"
    })
    @DisplayName("Should hand over the value that the client meant")
    void shouldHandOverTheValueThatTheClientMeant(String encoded, String meant) throws Exception {
        assertEquals(Map.of("text", meant), acceptedParameters("text=" + encoded));
    }

    @ParameterizedTest
    @TypeGeneratorSource(value = TextGenerator.class, count = 20)
    @DisplayName("Should hand over any text unchanged, for both ways to encode a space")
    void shouldHandOverAnyTextUnchanged(String text) throws Exception {
        String encoded = URLEncoder.encode(text, StandardCharsets.UTF_8);

        assertEquals(Map.of("text", text), acceptedParameters("text=" + encoded));
        assertEquals(Map.of("text", text), acceptedParameters("text=" + encoded.replace("+", "%20")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "filter%5Bcolor%5D | filter[color]",
            "ids[]             | ids[]",
            "gr%C3%B6%C3%9Fe   | größe",
            "$top              | $top"
    })
    @DisplayName("Should hand over the name that the client meant")
    void shouldHandOverTheNameThatTheClientMeant(String encoded, String meant) throws Exception {
        assertEquals(Map.of(meant, "x"), acceptedParameters(encoded + "=x"));
    }

    @Test
    @DisplayName("Should accept a name with more than 64 characters")
    void shouldAcceptALongName() throws Exception {
        String name = Generators.letterStrings(65, 200).next();

        assertEquals(Map.of(name, "x"), acceptedParameters(name + "=x"));
    }

    @Test
    @DisplayName("Should split the query into its parameters")
    void shouldSplitTheQuery() throws Exception {
        assertEquals(Map.of("a", "1", "b", "2"), acceptedParameters("a=1&&b=2&"));
        assertEquals(Map.of("a", "b=c"), acceptedParameters("a=b=c"));
        assertEquals(Map.of("a", "1;b=2"), acceptedParameters("a=1;b=2"));
        assertEquals(Map.of("flag", "", "empty", ""), acceptedParameters("flag&empty="));
        assertEquals(Map.of(), acceptedParameters("&"));
        assertEquals(Map.of(), acceptedParameters(""));
    }

    @Test
    @DisplayName("Should take the first value of a repeated parameter and not check the others")
    void shouldTakeTheFirstValue() throws Exception {
        assertEquals(Map.of("a", "1"), acceptedParameters("a=1&a=2"));
        assertEquals(Map.of("a", "1"), acceptedParameters("a=1&%61=2"));
        assertEquals(Map.of("a", "1"), acceptedParameters("a=1&a=%ZZ"));
        assertEquals(Map.of("a", "1", "A", "2"), acceptedParameters("a=1&A=2"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"text=%ZZ", "text=100%", "text=%C0%AF", "text=K%F6ln", "%ZZ=x", "gr%F6sse=x"})
    @DisplayName("Should refuse a broken encoding with 400, because it is a fault of the client")
    void shouldRefuseABrokenEncoding(String query) throws Exception {
        assertRefused(query, UrlSecurityFailureType.INVALID_ENCODING);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text=hello%2520world", "text=x%250D%250Ay", "text=%253Cb%253E", "%2561=x",
            "next=https%3A%2F%2Fexample.com%2F%3Fq%3Da%2520b"})
    @DisplayName("Should refuse what is encoded twice")
    void shouldRefuseWhatIsEncodedTwice(String query) throws Exception {
        assertRefused(query, UrlSecurityFailureType.DOUBLE_ENCODING);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text=[1]", "text=\"x\"", "text=ö"})
    @DisplayName("Should refuse a value with a character that has to be encoded")
    void shouldRefuseARawCharacter(String query) throws Exception {
        assertRefused(query, UrlSecurityFailureType.INVALID_CHARACTER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text=x%C2%A0y", "text=x%E2%80%8By", "text=x%E2%80%A8y", "text=o%CC%88"})
    @DisplayName("Should refuse a value with an invisible or a combining character")
    void shouldRefuseAnInvisibleCharacter(String query) throws Exception {
        assertRefused(query, UrlSecurityFailureType.INVALID_CHARACTER);
    }

    @ParameterizedTest
    @CsvSource({
            "%0D%0Aname=x, CONTROL_CHARACTERS",
            "na%09me=x, CONTROL_CHARACTERS",
            "na%E2%80%8Bme=x, INVALID_CHARACTER",
            "first+name=x, INVALID_CHARACTER",
            "a%3Db=x, INVALID_CHARACTER",
            "=x, MALFORMED_INPUT",
            "a=1&=x, MALFORMED_INPUT"
    })
    @DisplayName("Should refuse a name that does not belong in the name of an attribute")
    void shouldRefuseAName(String query, UrlSecurityFailureType reason) throws Exception {
        assertRefused(query, reason);
    }

    /** Sends the query, expects that the gateway accepts it, and returns what reaches the flow. */
    private Map<String, String> acceptedParameters(String query) throws IOException {
        String answer = send(query);

        assertTrue(answer.startsWith("HTTP/1.1 200 "), () -> "The query " + query + " should be accepted: " + answer);
        return received.remove().queryParameters();
    }

    private void assertRefused(String query, UrlSecurityFailureType reason) throws IOException {
        String answer = send(query);

        assertTrue(answer.startsWith("HTTP/1.1 400 "), answer);
        assertTrue(answer.contains(ProblemDetail.CONTENT_TYPE), answer);
        assertTrue(answer.contains(reason.getDescription()), answer);
        assertTrue(received.isEmpty(), "Nothing should reach the flow");
        assertEquals(Map.of(reason, 1L), refusals.getAllCounts(), "The metrics should count the refusal once");
        assertEquals(0, gateway.getGatewaySecurityEvents().getCount(EventType.HANDLER_ERROR),
                "A client should not be able to raise the counter for faults of the gateway");
        LogAsserts.assertSingleLogMessagePresentContaining(TestLogLevel.WARN,
                RestApiLogMessages.WARN.SECURITY_VIOLATION.resolveIdentifierString());
        LogAsserts.assertNoLogMessagePresent(TestLogLevel.ERROR, GatewayRequestHandler.class);
    }

    /** Sends the query as it is and returns the complete answer. The client of the JDK refuses {@code %ZZ} itself. */
    private String send(String query) throws IOException {
        try (var socket = new Socket(LoopbackServer.HOST, server.port())) {
            socket.setSoTimeout(TIMEOUT_MILLIS);
            socket.getOutputStream().write("""
                    GET %s?%s HTTP/1.1\r
                    Host: %s\r
                    Connection: close\r
                    \r
                    """.formatted(PATH, query, LoopbackServer.HOST).getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Texts with letters, digits, spaces and most other characters of a keyboard. The characters
     * {@code % / \ . :} are left out, because the gateway refuses some of their combinations.
     */
    public static final class TextGenerator implements TypedGenerator<String> {

        private final TypedGenerator<String> texts =
                Generators.strings("abcxyzABCXYZ0189 äöüÄÖÜßéèñ€!\"#$&'()*+,-;<=>?@[]^_`{|}~", 1, 80);

        @Override
        public String next() {
            return texts.next();
        }

        @Override
        public Class<String> getType() {
            return String.class;
        }
    }
}
