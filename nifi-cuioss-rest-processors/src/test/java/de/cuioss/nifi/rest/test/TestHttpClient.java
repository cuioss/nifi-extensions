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

/**
 * HTTP client for tests whose requests cannot wait forever.
 * <p>
 * The JDK client has no timeout by default, so one missing answer blocks the whole build. It also
 * offers every plain-text server an upgrade to HTTP/2, which adds headers the test did not set;
 * this client speaks HTTP/1.1, as the gateway does.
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
     * Sends a request once and waits for the answer, but not longer than the timeout.
     *
     * @throws java.net.http.HttpTimeoutException if no answer arrives in time
     */
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> bodyHandler)
            throws IOException, InterruptedException {
        return client.send(
                HttpRequest.newBuilder(request, (name, value) -> true).timeout(TIMEOUT).build(), bodyHandler);
    }
}
