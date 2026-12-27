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

import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;

/**
 * Embedded Jetty server for tests that listens on {@value #HOST} only.
 * <p>
 * The address matters: on macOS, a listener on all interfaces can be given a port that another
 * program already holds on {@value #HOST}. Calls to {@value #HOST} then reach that program instead
 * of the test server, and the test fails at random or waits for an answer that never comes.
 *
 * @param server the running server
 * @param port   the port the server listens on
 */
public record LoopbackServer(Server server, int port) implements AutoCloseable {

    /** The address test servers listen on, and the one tests call them by. */
    public static final String HOST = "127.0.0.1";

    /**
     * A second address of the same machine. Calls to it reach a server that listens on all
     * interfaces, but none that listens on {@value #HOST} only.
     */
    public static final String OTHER_HOST = "::1";

    /**
     * Starts a server on a free port.
     *
     * @param handler the handler that answers the requests
     * @return the running server; the caller closes it
     */
    public static LoopbackServer start(Handler handler) throws Exception {
        var server = new Server();
        var connector = new ServerConnector(server);
        connector.setHost(HOST);
        connector.setPort(0);
        server.addConnector(connector);
        server.setHandler(handler);
        server.start();
        return new LoopbackServer(server, connector.getLocalPort());
    }

    /**
     * Tells whether this machine has {@link #OTHER_HOST}, which is missing without IPv6.
     */
    public static boolean isOtherHostAvailable() throws IOException {
        return NetworkInterface.getByInetAddress(InetAddress.getByName(OTHER_HOST)) != null;
    }

    /**
     * Returns the address of a path on this server.
     *
     * @param path the path, starting with a slash, with an optional query
     */
    public URI uri(String path) {
        return URI.create("http://" + HOST + ":" + port + path);
    }

    @Override
    public void close() throws Exception {
        server.stop();
    }
}
