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
import de.cuioss.http.security.core.HttpSecurityValidator;
import de.cuioss.http.security.core.UrlSecurityFailureType;
import de.cuioss.http.security.core.ValidationType;
import de.cuioss.http.security.exceptions.UrlSecurityException;
import de.cuioss.http.security.monitoring.SecurityEventCounter;
import de.cuioss.http.security.pipeline.AbstractValidationPipeline;
import de.cuioss.http.security.pipeline.PipelineFactory;
import de.cuioss.http.security.validation.DecodingStage;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The checks of cui-http for the parts of a request.
 * <p>
 * Each check needs the part as the client sent it. The checks for the path and the query decode it
 * themselves, so a part that was decoded before would be decoded twice. If a part breaks a rule, the
 * check counts that and throws a {@link UrlSecurityException}.
 *
 * @param path           checks and decodes the path
 * @param parameterName  checks and decodes the name of a query parameter
 * @param parameterValue checks and decodes the value of a query parameter
 * @param headerValue    checks the value of a header
 */
public record RequestChecks(
HttpSecurityValidator path,
HttpSecurityValidator parameterName,
HttpSecurityValidator parameterValue,
HttpSecurityValidator headerValue) {

    /**
     * Creates the checks.
     *
     * @param configuration the rules for the path, the query values and the header values. None of its
     *                      settings that an operator can change has an effect on names
     * @param events        counts the refused requests
     * @return the checks, never {@code null}
     */
    public static RequestChecks create(SecurityConfiguration configuration, SecurityEventCounter events) {
        return new RequestChecks(
                PipelineFactory.createUrlPathPipeline(configuration, events),
                new ParameterNameCheck(configuration, events),
                PipelineFactory.createUrlParameterPipeline(configuration, events),
                PipelineFactory.createHeaderValuePipeline(configuration, events));
    }

    /**
     * Splits a query into its parameters, checks them, and decodes them once.
     * <p>
     * A parameter becomes one attribute of the FlowFile, so only its first value counts. Further values
     * are left out without a check.
     *
     * @param rawQuery the query as the client sent it, or {@code null} if the request has none
     * @return the value of each parameter, in the order of the query. The value of a parameter without
     *         {@code =} is empty
     * @throws UrlSecurityException if a name or a value breaks a rule
     */
    Map<String, String> readQuery(@Nullable String rawQuery) {
        Map<String, String> parameters = new LinkedHashMap<>();
        if (rawQuery == null) {
            return parameters;
        }
        for (String parameter : rawQuery.split("&")) {
            if (parameter.isEmpty()) {
                continue;
            }
            int nameEnd = parameter.indexOf('=');
            String rawName = nameEnd < 0 ? parameter : parameter.substring(0, nameEnd);
            String rawValue = nameEnd < 0 ? "" : parameter.substring(nameEnd + 1);
            String name = parameterName.validate(rawName).orElse(rawName);
            if (!parameters.containsKey(name)) {
                parameters.put(name, parameterValue.validate(rawValue).orElse(rawValue));
            }
        }
        return parameters;
    }

    /**
     * Decodes a name and refuses what does not belong in the name of an attribute: a broken encoding,
     * control characters such as a line break, invisible characters, and the characters that separate
     * parameters.
     * <p>
     * The pipeline of cui-http for names refuses more: names with more than 64 characters, and brackets
     * that are not encoded. Many clients send such names, for example {@code ids[]=1}, and they do no harm here.
     */
    private static final class ParameterNameCheck extends AbstractValidationPipeline {

        ParameterNameCheck(SecurityConfiguration configuration, SecurityEventCounter events) {
            super(List.of(ParameterNameCheck::refuseMissingName,
                    new DecodingStage(configuration, ValidationType.PARAMETER_NAME)), events);
        }

        @Override
        public ValidationType getValidationType() {
            return ValidationType.PARAMETER_NAME;
        }

        private static Optional<String> refuseMissingName(@Nullable String rawName) {
            if (rawName != null && rawName.isEmpty()) {
                throw UrlSecurityException.builder()
                        .failureType(UrlSecurityFailureType.MALFORMED_INPUT)
                        .validationType(ValidationType.PARAMETER_NAME)
                        .originalInput(rawName)
                        .detail("The parameter has no name")
                        .build();
            }
            return Optional.ofNullable(rawName);
        }
    }
}
