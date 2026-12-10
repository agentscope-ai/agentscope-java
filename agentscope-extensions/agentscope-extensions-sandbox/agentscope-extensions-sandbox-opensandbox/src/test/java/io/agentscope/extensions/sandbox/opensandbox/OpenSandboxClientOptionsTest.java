/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.sandbox.opensandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OpenSandboxClientOptionsTest {

    @Test
    void endpointWithoutSchemeDefaultsToHttp() {
        OpenSandboxEndpoint endpoint = OpenSandboxEndpoint.parse("sandbox.example.com:8090");

        assertEquals("http", endpoint.protocol());
        assertEquals("sandbox.example.com:8090", endpoint.domain());
    }

    @Test
    void endpointWithHttpsSeparatesProtocolAndDomain() {
        OpenSandboxEndpoint endpoint = OpenSandboxEndpoint.parse("https://sandbox.example.com/");

        assertEquals("https", endpoint.protocol());
        assertEquals("sandbox.example.com", endpoint.domain());
    }

    @Test
    void endpointRejectsPathAndUnsupportedScheme() {
        assertThrows(
                IllegalArgumentException.class,
                () -> OpenSandboxEndpoint.parse("http://localhost:8080/v1"));
        assertThrows(
                IllegalArgumentException.class,
                () -> OpenSandboxEndpoint.parse("ftp://localhost:8080"));
        assertThrows(NullPointerException.class, () -> OpenSandboxEndpoint.parse(null));
        assertThrows(IllegalArgumentException.class, () -> OpenSandboxEndpoint.parse(" "));
        assertThrows(
                IllegalArgumentException.class,
                () -> OpenSandboxEndpoint.parse("http://localhost:8080?debug=true"));
        assertThrows(
                IllegalArgumentException.class,
                () -> OpenSandboxEndpoint.parse("http://localhost:8080#fragment"));
        assertThrows(
                IllegalArgumentException.class,
                () -> OpenSandboxEndpoint.parse("http:///missing-host"));
        assertThrows(
                IllegalArgumentException.class, () -> OpenSandboxEndpoint.parse("https://:8443"));
    }

    @Test
    void malformedEndpointUsesFriendlyValidationMessage() {
        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                OpenSandboxEndpoint.parse(
                                        "http://example.com:8080/path with spaces"));

        assertTrue(error.getMessage().startsWith("Invalid OpenSandbox endpoint:"));
        assertInstanceOf(IllegalArgumentException.class, error.getCause());
    }

    @Test
    void defaultsMatchOpenSandboxRuntimeContract() {
        OpenSandboxClientOptions options = new OpenSandboxClientOptions();

        assertEquals("opensandbox", options.getType());
        assertEquals("http://localhost:8080", options.getEndpoint());
        assertEquals("ubuntu:22.04", options.getImage());
        assertEquals(List.of("tail", "-f", "/dev/null"), options.getEntrypoint());
        assertEquals(Map.of("cpu", "1", "memory", "2Gi"), options.getResourceLimits());
        assertEquals(600, options.getSandboxTimeoutSeconds());
        assertEquals(30, options.getReadyTimeoutSeconds());
        assertEquals(30, options.getRequestTimeoutSeconds());
        assertEquals(0, options.getRenewalExtendSeconds());
    }

    @Test
    void invalidValuesAreRejected() {
        OpenSandboxClientOptions options = new OpenSandboxClientOptions();

        assertThrows(IllegalArgumentException.class, () -> options.setReadyTimeoutSeconds(0));
        assertThrows(IllegalArgumentException.class, () -> options.setRequestTimeoutSeconds(-1));
        assertThrows(IllegalArgumentException.class, () -> options.setSandboxTimeoutSeconds(0));
        assertThrows(IllegalArgumentException.class, () -> options.setImage(null));
        assertThrows(IllegalArgumentException.class, () -> options.setImage(" "));
        assertThrows(IllegalArgumentException.class, () -> options.setEntrypoint(null));
        assertThrows(IllegalArgumentException.class, () -> options.setEntrypoint(List.of()));
        assertThrows(
                IllegalArgumentException.class, () -> options.setEntrypoint(List.of("echo", " ")));
        assertThrows(IllegalArgumentException.class, () -> options.setResourceLimits(null));
        assertThrows(
                IllegalArgumentException.class, () -> options.setResourceLimits(Map.of(" ", "1")));
        assertThrows(
                IllegalArgumentException.class,
                () -> options.setResourceLimits(Map.of("cpu", " ")));
        Map<String, String> nullKey = new LinkedHashMap<>();
        nullKey.put(null, "1");
        assertThrows(IllegalArgumentException.class, () -> options.setResourceLimits(nullKey));
        Map<String, String> nullValue = new LinkedHashMap<>();
        nullValue.put("cpu", null);
        assertThrows(IllegalArgumentException.class, () -> options.setResourceLimits(nullValue));
    }

    @Test
    void rejectedNullValuesDoNotBecomeExplicitOptions() {
        OpenSandboxClientOptions options = new OpenSandboxClientOptions();

        assertThrows(NullPointerException.class, () -> options.setEndpoint(null));
        assertThrows(IllegalArgumentException.class, () -> options.setImage(null));
        assertThrows(IllegalArgumentException.class, () -> options.setEntrypoint(null));
        assertThrows(IllegalArgumentException.class, () -> options.setResourceLimits(null));

        assertFalse(options.isEndpointSet());
        assertFalse(options.isImageSet());
        assertFalse(options.isEntrypointSet());
        assertFalse(options.isResourceLimitsSet());
    }

    @Test
    void nullApiKeyMeansUnset() {
        OpenSandboxClientOptions options = new OpenSandboxClientOptions();

        options.setApiKey("secret");
        options.setApiKey(null);

        assertFalse(options.isApiKeySet());
    }

    @Test
    void renewalExtendSecondsAcceptsOnlyZeroOrServerBounds() {
        OpenSandboxClientOptions options = new OpenSandboxClientOptions();

        options.setRenewalExtendSeconds(0);
        assertEquals(0, options.getRenewalExtendSeconds());
        options.setRenewalExtendSeconds(300);
        assertEquals(300, options.getRenewalExtendSeconds());
        options.setRenewalExtendSeconds(86400);
        assertEquals(86400, options.getRenewalExtendSeconds());

        assertThrows(IllegalArgumentException.class, () -> options.setRenewalExtendSeconds(1));
        assertThrows(IllegalArgumentException.class, () -> options.setRenewalExtendSeconds(299));
        assertThrows(IllegalArgumentException.class, () -> options.setRenewalExtendSeconds(86401));
        assertThrows(IllegalArgumentException.class, () -> options.setRenewalExtendSeconds(-1));
    }

    @Test
    void createClientReturnsOpenSandboxClient() {
        assertInstanceOf(OpenSandboxClient.class, new OpenSandboxClientOptions().createClient());
    }

    @Test
    void copyIsIndependentAndPreservesAllValues() {
        OpenSandboxClientOptions source = new OpenSandboxClientOptions();
        source.setEndpoint(" https://sandbox.example.com:8443 ");
        source.setApiKey("secret");
        source.setImage("ubuntu:24.04");
        source.setEntrypoint(List.of("sleep", "infinity"));
        source.setResourceLimits(Map.of("cpu", "2", "memory", "4Gi"));
        source.setSandboxTimeoutSeconds(901);
        source.setReadyTimeoutSeconds(41);
        source.setRequestTimeoutSeconds(42);
        source.setRenewalExtendSeconds(600);
        source.setUseServerProxy(true);

        OpenSandboxClientOptions copy = OpenSandboxClientOptions.copyOf(source);

        assertNotSame(source, copy);
        assertEquals("https://sandbox.example.com:8443", copy.getEndpoint());
        assertEquals("secret", copy.getApiKey());
        assertEquals("ubuntu:24.04", copy.getImage());
        assertEquals(List.of("sleep", "infinity"), copy.getEntrypoint());
        assertEquals(Map.of("cpu", "2", "memory", "4Gi"), copy.getResourceLimits());
        assertEquals(901, copy.getSandboxTimeoutSeconds());
        assertEquals(41, copy.getReadyTimeoutSeconds());
        assertEquals(42, copy.getRequestTimeoutSeconds());
        assertEquals(600, copy.getRenewalExtendSeconds());
        assertTrue(copy.isUseServerProxy());
    }

    @Test
    void copyOfPreservesExplicitFieldFlags() {
        OpenSandboxClientOptions source = new OpenSandboxClientOptions();
        source.setEndpoint("https://sandbox.example.com:8443");
        source.setApiKey("secret");

        OpenSandboxClientOptions copy = OpenSandboxClientOptions.copyOf(source);

        assertTrue(copy.isEndpointSet());
        assertTrue(copy.isApiKeySet());
        assertFalse(copy.isImageSet());
        assertFalse(copy.isEntrypointSet());
        assertFalse(copy.isResourceLimitsSet());
        assertFalse(copy.isSandboxTimeoutSecondsSet());
        assertFalse(copy.isReadyTimeoutSecondsSet());
        assertFalse(copy.isRequestTimeoutSecondsSet());
        assertFalse(copy.isRenewalExtendSecondsSet());
        assertFalse(copy.isUseServerProxySet());
    }
}
