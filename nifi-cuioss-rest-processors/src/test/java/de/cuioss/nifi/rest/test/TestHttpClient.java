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
package de.cuioss.nifi.rest.test;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * HTTP client for tests whose requests cannot wait forever.
 * <p>
 * The JDK client has no timeout by default, so one missing answer blocks the whole build. The
 * timeout that a request can have is not enough: with Java 21 and 25 it ends when the headers have
 * arrived, and a missing body still blocks. The JDK client also offers every plain-text server an
 * upgrade to HTTP/2, which adds headers the test did not set; this client speaks HTTP/1.1, as the
 * gateway does.
 */
public final class TestHttpClient {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient client;

    /** Creates a client for plain HTTP. */
    public TestHttpClient() {
        this(HttpClient.newBuilder());
    }

    /**
     * Creates a client for HTTPS.
     *
     * @param sslContext decides which server certificates are trusted
     */
    public TestHttpClient(SSLContext sslContext) {
        this(HttpClient.newBuilder().sslContext(sslContext));
    }

    private TestHttpClient(HttpClient.Builder builder) {
        client = builder.version(HttpClient.Version.HTTP_1_1).build();
    }

    /**
     * Sends a request once and waits for the complete answer. If it is not there in time, the test
     * fails with an {@link AssertionError}. So a test that expects an {@link IOException} as refusal
     * cannot take silence for one.
     */
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> bodyHandler)
            throws IOException, InterruptedException {
        return assertTimeoutPreemptively(TIMEOUT, () -> client.send(request, bodyHandler),
                () -> "No complete answer to " + request.method() + " " + request.uri());
    }
}
