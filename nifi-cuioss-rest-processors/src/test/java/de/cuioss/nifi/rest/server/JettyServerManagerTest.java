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
package de.cuioss.nifi.rest.server;

import de.cuioss.nifi.rest.test.LoopbackServer;
import de.cuioss.nifi.rest.test.TestHttpClient;
import de.cuioss.test.juli.LogAsserts;
import de.cuioss.test.juli.TestLogLevel;
import de.cuioss.test.juli.junit5.EnableTestLogger;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.api.*;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@DisplayName("JettyServerManager")
@EnableTestLogger
class JettyServerManagerTest {

    private JettyServerManager manager;

    @BeforeEach
    void setUp() {
        manager = new JettyServerManager();
    }

    @AfterEach
    void tearDown() {
        manager.stop();
    }

    private static Handler echoHandler() {
        return new Handler.Abstract() {
            @Override
            public boolean handle(Request request, Response response, Callback callback) {
                response.setStatus(200);
                byte[] body = "OK".getBytes(StandardCharsets.UTF_8);
                response.getHeaders().put("Content-Length", body.length);
                response.write(true, ByteBuffer.wrap(body), callback);
                return true;
            }
        };
    }

    @Nested
    @DisplayName("Lifecycle")
    class Lifecycle {

        @Test
        @DisplayName("Should start on specified port")
        void shouldStartOnSpecifiedPort() {
            manager.start(0, LoopbackServer.HOST, echoHandler(), null);

            assertTrue(manager.isRunning());
            assertTrue(manager.getPort() > 0);
        }

        @Test
        @DisplayName("Should stop gracefully")
        void shouldStopGracefully() {
            manager.start(0, LoopbackServer.HOST, echoHandler(), null);
            assertTrue(manager.isRunning());

            manager.stop();

            assertFalse(manager.isRunning());
        }

        @Test
        @DisplayName("Should reject double start")
        void shouldRejectDoubleStart() {
            manager.start(0, LoopbackServer.HOST, echoHandler(), null);

            var handler = echoHandler();
            assertThrows(IllegalStateException.class,
                    () -> manager.start(0, LoopbackServer.HOST, handler, null));
        }

        @Test
        @DisplayName("Should allow restart after stop")
        void shouldAllowRestartAfterStop() {
            manager.start(0, LoopbackServer.HOST, echoHandler(), null);
            manager.stop();

            manager.start(0, LoopbackServer.HOST, echoHandler(), null);

            assertTrue(manager.isRunning());
        }

        @Test
        @DisplayName("Should handle stop when never started")
        void shouldHandleStopWhenNeverStarted() {
            assertDoesNotThrow(() -> manager.stop());
        }

        @Test
        @DisplayName("Should return -1 port when not running")
        void shouldReturnNegativePortWhenNotRunning() {
            assertEquals(-1, manager.getPort());
        }

        @Test
        @DisplayName("Should clean up after failed start and allow retry")
        void shouldCleanUpAfterFailedStartAndAllowRetry() {
            // Arrange — occupy a port so the second manager's bind fails
            var blocker = new JettyServerManager();
            try {
                blocker.start(0, LoopbackServer.HOST, echoHandler(), null);
                int occupiedPort = blocker.getPort();

                var handler = echoHandler();
                assertThrows(IllegalStateException.class,
                        () -> manager.start(occupiedPort, LoopbackServer.HOST, handler, null),
                        "Starting on an occupied port must fail");

                // The partially-started server must be cleaned up...
                assertFalse(manager.isRunning(), "Manager must not report running after failed start");
                assertEquals(-1, manager.getPort());

                // ...and a subsequent start on a free port must succeed
                manager.start(0, LoopbackServer.HOST, echoHandler(), null);
                assertTrue(manager.isRunning());
            } finally {
                blocker.stop();
            }
        }
    }

    @Nested
    @DisplayName("HTTP Round-Trip")
    class HttpRoundTrip {

        @Test
        @DisplayName("Should accept HTTP request")
        void shouldAcceptHttpRequest() throws Exception {
            manager.start(0, LoopbackServer.HOST, echoHandler(), null);

            var client = new TestHttpClient();
            var response = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + manager.getPort() + "/test"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertEquals("OK", response.body());
        }
    }

    @Nested
    @DisplayName("Host Binding")
    class HostBinding {

        private final AtomicInteger requests = new AtomicInteger();

        @BeforeEach
        void requireOtherHost() throws Exception {
            assumeTrue(LoopbackServer.isOtherHostAvailable(),
                    "Without a second local address, one host cannot be told from all interfaces");
        }

        @Test
        @DisplayName("Should bind to the specified host only")
        void shouldBindToSpecifiedHostOnly() throws Exception {
            manager.start(0, LoopbackServer.HOST, countingHandler(), null);

            assertEquals(0, requestsReceivedOn("[" + LoopbackServer.OTHER_HOST + "]"),
                    "The server should not listen on another address");
            assertEquals(1, requestsReceivedOn(LoopbackServer.HOST),
                    "The server should listen on the specified host");
        }

        @Test
        @DisplayName("Should bind to all interfaces when host is null")
        void shouldBindToAllInterfacesWhenHostIsNull() throws Exception {
            manager.start(portFreeOnOtherHost(), null, countingHandler(), null);

            assertEquals(1, requestsReceivedOn("[" + LoopbackServer.OTHER_HOST + "]"),
                    "The server should listen on every address");
        }

        private Handler countingHandler() {
            return new Handler.Wrapper(echoHandler()) {
                @Override
                public boolean handle(Request request, Response response, Callback callback) throws Exception {
                    requests.incrementAndGet();
                    return super.handle(request, response, callback);
                }
            };
        }

        /**
         * Sends one request to the port of the manager and returns how many requests arrived at the
         * manager's server. The answer itself proves nothing: on the other address, a different
         * program may hold the same port.
         */
        private int requestsReceivedOn(String host) throws InterruptedException {
            int before = requests.get();
            try {
                new TestHttpClient().send(
                        HttpRequest.newBuilder(URI.create("http://" + host + ":" + manager.getPort() + "/test"))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                // Nobody listens there. The count below shows it.
            }
            return requests.get() - before;
        }

        /**
         * Returns a port that no program holds on the other address. A listener on all interfaces
         * that asks for any free port gets no such guarantee, see {@link LoopbackServer}.
         */
        private static int portFreeOnOtherHost() throws IOException {
            try (var socket = new ServerSocket(0, 1, InetAddress.getByName(LoopbackServer.OTHER_HOST))) {
                return socket.getLocalPort();
            }
        }
    }

    @Nested
    @DisplayName("HTTPS Round-Trip")
    class HttpsRoundTrip {

        @Test
        @DisplayName("Should accept HTTPS request with SSL context")
        void shouldAcceptHttpsRequest() throws Exception {
            SSLContext serverSslContext = createSelfSignedSslContext();
            manager.start(0, LoopbackServer.HOST, echoHandler(), serverSslContext);

            assertTrue(manager.isRunning());
            assertTrue(manager.getPort() > 0);

            // Create client that trusts the self-signed cert
            var client = new TestHttpClient(createTestTrustSslContext());

            var response = client.send(
                    HttpRequest.newBuilder(URI.create("https://localhost:" + manager.getPort() + "/test"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertEquals("OK", response.body());
        }

        @Test
        @DisplayName("Should reject plain HTTP on HTTPS port")
        void shouldRejectPlainHttpOnHttpsPort() throws Exception {
            SSLContext serverSslContext = createSelfSignedSslContext();
            manager.start(0, LoopbackServer.HOST, echoHandler(), serverSslContext);

            var client = new TestHttpClient();

            assertThrows(IOException.class, () -> client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + manager.getPort() + "/test"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString()));
        }
    }

    @Nested
    @DisplayName("Logging")
    class Logging {

        @Test
        @DisplayName("Should log server started")
        void shouldLogServerStarted() {
            manager.start(0, LoopbackServer.HOST, echoHandler(), null);

            LogAsserts.assertLogMessagePresentContaining(TestLogLevel.INFO, "REST-1:");
        }

        @Test
        @DisplayName("Should log server stopped")
        void shouldLogServerStopped() {
            manager.start(0, LoopbackServer.HOST, echoHandler(), null);
            manager.stop();

            LogAsserts.assertLogMessagePresentContaining(TestLogLevel.INFO, "REST-2:");
        }
    }

    private static final String TEST_KEYSTORE = "test-keystore.p12";
    private static final char[] KEYSTORE_PASSWORD = "changeit".toCharArray();

    /**
     * Loads the test PKCS12 keystore from classpath and creates an SSLContext.
     */
    @SuppressWarnings("java:S6437") // Hardcoded password intentional in tests
    private static SSLContext createSelfSignedSslContext() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (var is = JettyServerManagerTest.class.getClassLoader().getResourceAsStream(TEST_KEYSTORE)) {
            keyStore.load(is, KEYSTORE_PASSWORD);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, KEYSTORE_PASSWORD);

        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(kmf.getKeyManagers(), null, new SecureRandom());
        return sslContext;
    }

    /**
     * Creates an SSLContext that trusts the test keystore's self-signed certificate.
     * Uses the same keystore as trust material (the server cert is also the CA cert).
     */
    @SuppressWarnings("java:S6437") // Hardcoded password intentional in tests
    private static SSLContext createTestTrustSslContext() throws Exception {
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        try (var is = JettyServerManagerTest.class.getClassLoader().getResourceAsStream(TEST_KEYSTORE)) {
            trustStore.load(is, KEYSTORE_PASSWORD);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, tmf.getTrustManagers(), new SecureRandom());
        return sslContext;
    }
}
