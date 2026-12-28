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
package de.cuioss.nifi.jwt.util;

import de.cuioss.http.security.config.SecurityConfiguration;
import org.jspecify.annotations.Nullable;

import java.util.function.Function;

/**
 * The checks of incoming requests that an operator of the REST gateway can relax.
 * <p>
 * The gateway checks the path, the query values and the header values of every request with
 * {@link SecurityConfiguration#strict()}. Four of these rules can refuse a request that a client
 * sends for a good reason, so the processor has a property for each of them. Every other rule stays
 * strict.
 * <p>
 * The gateway and the Endpoint Tester of the custom UI both build their configuration here. So the
 * tester does not refuse a path that the gateway accepts.
 *
 * @param allowPathParameters              whether a path may contain a {@code ;}, for example
 *                                         {@code /cars;color=red}
 * @param allowLineBreaksInParameterValues whether a query value may contain a line break
 * @param allowEncodedLineBreaksInHeaders  whether a header value may contain {@code %0d} or
 *                                         {@code %0a}
 * @param failOnSuspiciousPatterns         whether to refuse a header value that starts with
 *                                         {@code javascript:} or {@code vbscript:}, and a query value
 *                                         that starts with one of these, {@code data:} or {@code file:}
 */
public record RequestSecurityConfig(
boolean allowPathParameters,
boolean allowLineBreaksInParameterValues,
boolean allowEncodedLineBreaksInHeaders,
boolean failOnSuspiciousPatterns) {

    /** Name of the gateway property for {@link #allowPathParameters()}. */
    public static final String ALLOW_PATH_PARAMETERS =
            "rest.gateway.security-config.allow-path-parameters";

    /** Name of the gateway property for {@link #allowLineBreaksInParameterValues()}. */
    public static final String ALLOW_LINE_BREAKS_IN_PARAMETER_VALUES =
            "rest.gateway.security-config.allow-line-breaks-in-parameter-values";

    /** Name of the gateway property for {@link #allowEncodedLineBreaksInHeaders()}. */
    public static final String ALLOW_ENCODED_LINE_BREAKS_IN_HEADERS =
            "rest.gateway.security-config.allow-encoded-line-breaks-in-headers";

    /** Name of the gateway property for {@link #failOnSuspiciousPatterns()}. */
    public static final String FAIL_ON_SUSPICIOUS_PATTERNS =
            "rest.gateway.security-config.fail-on-suspicious-patterns";

    /**
     * Reads the settings from the properties of a gateway processor.
     * <p>
     * A rule is relaxed only if its property says so clearly. A missing value leaves the rule strict,
     * and so does a value that is neither {@code true} nor {@code false}, such as a reference to a
     * NiFi parameter that the caller cannot resolve.
     *
     * @param properties returns the value of a property for its name, or {@code null} if it has none
     * @return the settings, never {@code null}
     */
    public static RequestSecurityConfig from(Function<String, @Nullable String> properties) {
        return new RequestSecurityConfig(
                Boolean.parseBoolean(properties.apply(ALLOW_PATH_PARAMETERS)),
                Boolean.parseBoolean(properties.apply(ALLOW_LINE_BREAKS_IN_PARAMETER_VALUES)),
                Boolean.parseBoolean(properties.apply(ALLOW_ENCODED_LINE_BREAKS_IN_HEADERS)),
                !"false".equalsIgnoreCase(properties.apply(FAIL_ON_SUSPICIOUS_PATTERNS)));
    }

    /**
     * Builds the configuration for the checks of cui-http: the strict preset with these four settings.
     *
     * @return the configuration, never {@code null}
     */
    public SecurityConfiguration toSecurityConfiguration() {
        // SecurityConfiguration has no copy method for failOnSuspiciousPatterns, and its builder starts
        // from defaults(), which is looser than strict(). So every other value is taken over from strict().
        SecurityConfiguration strict = SecurityConfiguration.strict();
        return SecurityConfiguration.builder()
                .allowPathParameters(allowPathParameters)
                .allowLineBreaksInParameterValues(allowLineBreaksInParameterValues)
                .allowEncodedLineBreaksInHeadersAndCookies(allowEncodedLineBreaksInHeaders)
                .failOnSuspiciousPatterns(failOnSuspiciousPatterns)
                .maxPathLength(strict.maxPathLength())
                .allowDoubleEncoding(strict.allowDoubleEncoding())
                .maxParameterNameLength(strict.maxParameterNameLength())
                .maxParameterValueLength(strict.maxParameterValueLength())
                .maxHeaderNameLength(strict.maxHeaderNameLength())
                .maxHeaderValueLength(strict.maxHeaderValueLength())
                .maxCookieNameLength(strict.maxCookieNameLength())
                .maxCookieValueLength(strict.maxCookieValueLength())
                .maxBodySize(strict.maxBodySize())
                .allowNullBytes(strict.allowNullBytes())
                .allowControlCharacters(strict.allowControlCharacters())
                .allowEncodedPathSeparators(strict.allowEncodedPathSeparators())
                .allowExtendedAscii(strict.allowExtendedAscii())
                .normalizeUnicode(strict.normalizeUnicode())
                .caseSensitiveComparison(strict.caseSensitiveComparison())
                .requireSecureCookies(strict.requireSecureCookies())
                .requireHttpOnlyCookies(strict.requireHttpOnlyCookies())
                .maxParameterCount(strict.maxParameterCount())
                .maxHeaderCount(strict.maxHeaderCount())
                .maxCookieCount(strict.maxCookieCount())
                .allowedHeaderNames(strict.allowedHeaderNames())
                .blockedHeaderNames(strict.blockedHeaderNames())
                .allowedContentTypes(strict.allowedContentTypes())
                .blockedContentTypes(strict.blockedContentTypes())
                .blockedPathPatterns(strict.blockedPathPatterns())
                .blockedParameterNames(strict.blockedParameterNames())
                .build();
    }
}
