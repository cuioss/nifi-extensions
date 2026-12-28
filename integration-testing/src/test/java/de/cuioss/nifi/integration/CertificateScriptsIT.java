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

import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the scripts that make and check the TLS certificate of the test environment:
 * {@code generate-certificates.sh} and {@code verify-certificates.sh}.
 *
 * <p>They matter once in about two years, shortly before the certificate ends.
 * Without a test, nobody would notice before that time that one of them no longer works.
 *
 * <p>The scripts run in copies in a temporary directory, the files of the checkout stay
 * untouched. No containers are needed, but {@code bash} and {@code openssl}, like in the
 * scripts that start the containers. Activated via the {@code integration-tests} Maven profile.
 */
@NullMarked
@DisplayName("Scripts for the TLS Certificate")
class CertificateScriptsIT {

    private static final String GENERATE = "generate-certificates.sh";
    private static final String VERIFY = "verify-certificates.sh";
    private static final String ALIAS = "localhost";
    private static final char[] PASSWORD = "password".toCharArray();

    static final List<String> CERTIFICATE_FILES = List.of(
            "keystore.p12", "truststore.p12", "localhost.crt", "localhost.cer", "localhost.key");

    /** The files after the first run of the script, in an empty directory. */
    private static Path firstSet;
    /** The files after another run, in a directory that contained the files of the first run. */
    private static Path secondSet;

    @TempDir
    private Path dockerDir;

    @BeforeAll
    static void generateTwoCertificates(@TempDir Path directory) throws IOException, InterruptedException {
        firstSet = generateIn(directory.resolve("first"), Map.of());
        secondSet = generateIn(directory.resolve("second"), readFiles(firstSet));
    }

    private static Path generateIn(Path dockerDir, Map<String, byte[]> presentFiles)
            throws IOException, InterruptedException {
        prepare(dockerDir, presentFiles);
        ScriptResult result = run(dockerDir, GENERATE, Map.of());
        assertEquals(0, result.exitCode(), result.output());
        return dockerDir.resolve("certificates");
    }

    @Nested
    @DisplayName("Making a Certificate")
    class GenerateTests {

        @Test
        @DisplayName("Should make a certificate for the names of both servers")
        void shouldMakeCertificateForBothServers() throws Exception {
            X509Certificate certificate = readCertificate(firstSet.resolve("localhost.crt"));

            // Type 2 is a DNS name
            List<Object> dnsNames = certificate.getSubjectAlternativeNames().stream()
                    .filter(name -> Integer.valueOf(2).equals(name.getFirst()))
                    .<Object>map(name -> name.get(1))
                    .toList();
            assertEquals(List.of("localhost", "keycloak", "nifi"), dnsNames);
        }

        @Test
        @DisplayName("Should make a certificate that macOS accepts: 825 days, for servers")
        void shouldMakeCertificateThatMacOsAccepts() throws Exception {
            X509Certificate certificate = readCertificate(firstSet.resolve("localhost.crt"));

            assertEquals(825, Duration.between(
                    certificate.getNotBefore().toInstant(), certificate.getNotAfter().toInstant()).toDays());
            assertEquals(List.of("1.3.6.1.5.5.7.3.1"), certificate.getExtendedKeyUsage(),
                    "extended key usage should be: TLS server");
        }

        @Test
        @DisplayName("Should make stores that Java can use")
        @SuppressWarnings("java:S6437") // Hardcoded password intentional in tests
        void shouldMakeStoresThatJavaCanUse() throws Exception {
            X509Certificate certificate = readCertificate(firstSet.resolve("localhost.crt"));
            KeyStore keyStore = KeyStore.getInstance(firstSet.resolve("keystore.p12").toFile(), PASSWORD);
            KeyStore trustStore = KeyStore.getInstance(firstSet.resolve("truststore.p12").toFile(), PASSWORD);

            assertAll(
                    () -> assertTrue(keyStore.isKeyEntry(ALIAS), "the keystore should contain the private key"),
                    () -> assertEquals(certificate, keyStore.getCertificate(ALIAS)),
                    () -> assertTrue(trustStore.isCertificateEntry(ALIAS), "Java should trust the certificate"),
                    () -> assertEquals(certificate, trustStore.getCertificate(ALIAS)));
        }

        @Test
        @DisplayName("Should make a private key that Keycloak can read as another user")
        void shouldMakeKeyThatKeycloakCanRead() throws Exception {
            assertTrue(Files.getPosixFilePermissions(firstSet.resolve("localhost.key"))
                    .contains(PosixFilePermission.OTHERS_READ));
        }

        @Test
        @DisplayName("Should replace all files")
        void shouldReplaceAllFiles() throws Exception {
            Map<String, byte[]> before = readFiles(firstSet);
            Map<String, byte[]> after = readFiles(secondSet);

            assertEquals(Set.copyOf(CERTIFICATE_FILES), after.keySet());
            after.forEach((file, content) -> assertFalse(Arrays.equals(before.get(file), content),
                    file + " should be new"));
        }

        @Test
        @DisplayName("Should keep the present files if a step fails")
        void shouldKeepPresentFilesIfStepFails() throws Exception {
            Map<String, byte[]> before = readFiles(firstSet);
            prepare(dockerDir, before);
            Path brokenTools = Files.createDirectory(dockerDir.resolve("broken-tools"));
            Path openssl = Files.writeString(brokenTools.resolve("openssl"), "#!/bin/bash\nexit 1\n");
            assertTrue(openssl.toFile().setExecutable(true));

            ScriptResult result = run(dockerDir, GENERATE,
                    Map.of("PATH", brokenTools + File.pathSeparator + searchPath()));

            assertNotEquals(0, result.exitCode(), result.output());
            assertUnchanged(before);
        }

        @Test
        @DisplayName("Should refuse to replace the files with a certificate that ends within 30 days")
        void shouldRefuseCertificateThatEndsSoon() throws Exception {
            Map<String, byte[]> before = readFiles(firstSet);
            prepare(dockerDir, before);

            ScriptResult result = run(dockerDir, GENERATE, Map.of("VALIDITY_DAYS", "30"));

            assertNotEquals(0, result.exitCode(), result.output());
            assertTrue(result.output().contains("it has to be valid for at least 30 more days"), result.output());
            assertUnchanged(before);
        }

        @Test
        @DisplayName("Should accept a certificate that ends after 31 days")
        void shouldAcceptCertificateThatEndsLater() throws Exception {
            prepare(dockerDir, Map.of());

            ScriptResult result = run(dockerDir, GENERATE, Map.of("VALIDITY_DAYS", "31"));

            assertEquals(0, result.exitCode(), result.output());
        }

        private void assertUnchanged(Map<String, byte[]> before) throws IOException {
            Map<String, byte[]> after = readFiles(dockerDir.resolve("certificates"));
            assertEquals(before.keySet(), after.keySet());
            before.forEach((file, content) -> assertArrayEquals(content, after.get(file), file));
        }
    }

    @Nested
    @DisplayName("Checking the Certificate")
    class VerifyTests {

        @Test
        @DisplayName("Should accept the files of one run and name the end date")
        void shouldAcceptFilesOfOneRun() throws Exception {
            Map<String, byte[]> files = readFiles(firstSet);

            ScriptResult result = verify(files);

            assertEquals(0, result.exitCode(), result.output());
            int year = readCertificate(firstSet.resolve("localhost.crt")).getNotAfter().toInstant()
                    .atOffset(ZoneOffset.UTC).getYear();
            assertTrue(result.output().contains("is valid until") && result.output().contains(year + " GMT"),
                    result.output());
        }

        @ParameterizedTest
        @FieldSource("de.cuioss.nifi.integration.CertificateScriptsIT#CERTIFICATE_FILES")
        @DisplayName("Should refuse a missing file")
        void shouldRefuseMissingFile(String file) throws Exception {
            Map<String, byte[]> files = readFiles(firstSet);
            files.remove(file);

            ScriptResult result = verify(files);

            assertRefused(result);
            assertTrue(result.output().contains(file + " is missing"), result.output());
        }

        @ParameterizedTest
        @FieldSource("de.cuioss.nifi.integration.CertificateScriptsIT#CERTIFICATE_FILES")
        @DisplayName("Should refuse a damaged file")
        void shouldRefuseDamagedFile(String file) throws Exception {
            Map<String, byte[]> files = readFiles(firstSet);
            files.put(file, new byte[0]);

            assertRefused(verify(files));
        }

        @ParameterizedTest
        @FieldSource("de.cuioss.nifi.integration.CertificateScriptsIT#CERTIFICATE_FILES")
        @DisplayName("Should refuse a file that belongs to another certificate")
        void shouldRefuseFileOfAnotherCertificate(String file) throws Exception {
            Map<String, byte[]> files = readFiles(firstSet);
            files.put(file, Files.readAllBytes(secondSet.resolve(file)));

            assertRefused(verify(files));
        }

        private ScriptResult verify(Map<String, byte[]> files) throws IOException, InterruptedException {
            prepare(dockerDir, files);
            return run(dockerDir, VERIFY, Map.of());
        }

        private void assertRefused(ScriptResult result) {
            assertNotEquals(0, result.exitCode(), result.output());
            assertTrue(result.output().contains("cannot be used") && result.output().contains(GENERATE),
                    "should say what is wrong and how to repair it: " + result.output());
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────

    private record ScriptResult(int exitCode, String output) {
    }

    /** Copies both scripts to the directory and puts the given files next to them. */
    private static void prepare(Path dockerDir, Map<String, byte[]> certificateFiles) throws IOException {
        Path maintenance = Files.createDirectories(dockerDir.resolve("maintenance"));
        for (String script : List.of(GENERATE, VERIFY)) {
            Path copy = Files.copy(Path.of("src/main/docker/maintenance", script), maintenance.resolve(script));
            assertTrue(copy.toFile().setExecutable(true));
        }
        Path certificates = Files.createDirectories(dockerDir.resolve("certificates"));
        for (Map.Entry<String, byte[]> file : certificateFiles.entrySet()) {
            Files.write(certificates.resolve(file.getKey()), file.getValue());
        }
    }

    private static ScriptResult run(Path dockerDir, String script, Map<String, String> environment)
            throws IOException, InterruptedException {
        Path output = Files.createTempFile(dockerDir, "output", ".txt");
        ProcessBuilder builder = new ProcessBuilder("bash", dockerDir.resolve("maintenance").resolve(script).toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile());
        builder.environment().remove("VALIDITY_DAYS");
        builder.environment().put("PATH", searchPath());
        builder.environment().putAll(environment);

        Process process = builder.start();
        if (!process.waitFor(2, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            fail(script + " did not end within two minutes: " + Files.readString(output));
        }
        return new ScriptResult(process.exitValue(), Files.readString(output));
    }

    /** The search path of this process, with the keytool of the running JDK first. */
    private static String searchPath() {
        return Path.of(System.getProperty("java.home"), "bin") + File.pathSeparator + System.getenv("PATH");
    }

    private static X509Certificate readCertificate(Path file) throws IOException, GeneralSecurityException {
        try (InputStream content = Files.newInputStream(file)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(content);
        }
    }

    private static Map<String, byte[]> readFiles(Path directory) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        try (var paths = Files.list(directory)) {
            for (Path path : paths.toList()) {
                files.put(path.getFileName().toString(), Files.readAllBytes(path));
            }
        }
        return files;
    }
}
