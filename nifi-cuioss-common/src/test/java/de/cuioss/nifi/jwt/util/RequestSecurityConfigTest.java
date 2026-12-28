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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("RequestSecurityConfig")
class RequestSecurityConfigTest {

    private static final RequestSecurityConfig STRICT = new RequestSecurityConfig(false, false, false, true);

    @Nested
    @DisplayName("Reading the properties")
    class ReadingTheProperties {

        @Test
        @DisplayName("Should be strict if no property is set")
        void shouldBeStrictWithoutProperties() {
            assertEquals(STRICT, RequestSecurityConfig.from(Map.<String, String>of()::get));
        }

        @Test
        @DisplayName("Should be strict if every property has its strict value")
        void shouldBeStrictWithStrictValues() {
            var properties = Map.of(
                    "rest.gateway.security-config.allow-path-parameters", "false",
                    "rest.gateway.security-config.allow-line-breaks-in-parameter-values", "false",
                    "rest.gateway.security-config.allow-encoded-line-breaks-in-headers", "false",
                    "rest.gateway.security-config.fail-on-suspicious-patterns", "true");

            assertEquals(STRICT, RequestSecurityConfig.from(properties::get));
        }

        @Test
        @DisplayName("Should relax only the rule whose property is set")
        void shouldRelaxOnlyTheRuleThatIsSet() {
            assertEquals(new RequestSecurityConfig(true, false, false, true),
                    with("rest.gateway.security-config.allow-path-parameters", "true"));
            assertEquals(new RequestSecurityConfig(false, true, false, true),
                    with("rest.gateway.security-config.allow-line-breaks-in-parameter-values", "true"));
            assertEquals(new RequestSecurityConfig(false, false, true, true),
                    with("rest.gateway.security-config.allow-encoded-line-breaks-in-headers", "true"));
            assertEquals(new RequestSecurityConfig(false, false, false, false),
                    with("rest.gateway.security-config.fail-on-suspicious-patterns", "false"));
        }

        @ParameterizedTest(name = "value: \"{0}\"")
        @NullAndEmptySource
        @ValueSource(strings = {"#{relax.the.checks}", "yes", "1", "truefalse"})
        @DisplayName("Should stay strict if a value is neither true nor false")
        void shouldStayStrictForUnclearValues(String value) {
            assertEquals(STRICT, RequestSecurityConfig.from(name -> value));
        }

        private static RequestSecurityConfig with(String name, String value) {
            return RequestSecurityConfig.from(Map.of(name, value)::get);
        }
    }

    @Nested
    @DisplayName("Configuration for cui-http")
    class ConfigurationForCuiHttp {

        /**
         * Also fails if a new version of cui-http brings a setting whose default is looser than the
         * strict value: {@link RequestSecurityConfig#toSecurityConfiguration()} has to copy it then.
         */
        @Test
        @DisplayName("Should equal the strict preset if nothing is relaxed")
        void shouldEqualTheStrictPreset() {
            assertEquals(SecurityConfiguration.strict(), STRICT.toSecurityConfiguration());
        }

        @Test
        @DisplayName("Should differ from the strict preset in the relaxed rule only")
        void shouldDifferInTheRelaxedRuleOnly() {
            SecurityConfiguration strict = SecurityConfiguration.strict();

            assertEquals(strict.withPathParameters(true),
                    new RequestSecurityConfig(true, false, false, true).toSecurityConfiguration());
            assertEquals(strict.withLineBreaksInParameterValues(true),
                    new RequestSecurityConfig(false, true, false, true).toSecurityConfiguration());
            assertEquals(strict.withEncodedLineBreaksInHeadersAndCookies(true),
                    new RequestSecurityConfig(false, false, true, true).toSecurityConfiguration());
        }

        /** There is no copy method for this setting, so the text with all settings is compared. */
        @Test
        @DisplayName("Should differ from the strict preset in failOnSuspiciousPatterns only")
        void shouldDifferInSuspiciousPatternsOnly() {
            String expected = SecurityConfiguration.strict().toString()
                    .replace("failOnSuspiciousPatterns=true", "failOnSuspiciousPatterns=false");

            assertEquals(expected,
                    new RequestSecurityConfig(false, false, false, false).toSecurityConfiguration().toString());
        }
    }
}
