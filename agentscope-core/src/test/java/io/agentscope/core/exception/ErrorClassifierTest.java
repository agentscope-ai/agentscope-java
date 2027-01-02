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
package io.agentscope.core.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ModelHttpException;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.model.transport.JdkHttpTransport;
import io.agentscope.core.model.transport.ReactorNettyHttpTransport;
import io.agentscope.core.model.transport.websocket.WebSocketTransportException;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException;
import java.net.ConnectException;
import java.net.HttpRetryException;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import org.apache.http.NoHttpResponseException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.core.Exceptions;

class ErrorClassifierTest {

    @ParameterizedTest
    @CsvSource({
        "401, AUTHENTICATION",
        "403, PERMISSION",
        "429, RATE_LIMIT",
        "400, INVALID_REQUEST",
        "404, INVALID_REQUEST",
        "422, INVALID_REQUEST",
        "418, INVALID_REQUEST",
        "500, UPSTREAM",
        "502, UPSTREAM",
        "503, UPSTREAM",
        "504, UPSTREAM"
    })
    void classifiesModelHttpExceptionStatusCodes(int statusCode, ErrorType expected) {
        ModelException wrapped =
                new ModelException(
                        "Provider failed with Bearer sk-secret-123",
                        new StubModelHttpException("raw secret payload", statusCode));

        ErrorInfo info = ErrorClassifier.classify(wrapped);
        assertEquals(expected, info.type());
        assertEquals(ErrorClassifier.genericMessage(expected), info.message());
        assertFalse(info.message().contains("sk-secret-123"));
        assertFalse(info.message().contains("raw secret payload"));
    }

    @Test
    void classifiesHttpTransportExceptionWithAndWithoutStatusCode() {
        assertEquals(
                ErrorType.AUTHENTICATION,
                ErrorClassifier.classify(new HttpTransportException("auth failed", 401, "secret"))
                        .type());
        assertEquals(
                ErrorType.UPSTREAM,
                ErrorClassifier.classify(new HttpTransportException("bad gateway", 502, "body"))
                        .type());
        assertEquals(
                ErrorType.CONNECTION,
                ErrorClassifier.classify(new HttpTransportException("Transport has been closed"))
                        .type());
        assertEquals(
                ErrorType.CONNECTION,
                ErrorClassifier.classify(
                                new WebSocketTransportException(
                                        "ws closed", null, "wss://example.com/ws", "CLOSED"))
                        .type());
    }

    @Test
    void extractsStatusReflectivelyAcrossMethodsFieldsAndNestedResponses() {
        assertEquals(
                ErrorType.AUTHENTICATION,
                ErrorClassifier.classify(new SdkStatusCodeMethodException(401)).type());
        assertEquals(
                ErrorType.PERMISSION,
                ErrorClassifier.classify(new SdkStatusMethodException(403)).type());
        assertEquals(
                ErrorType.RATE_LIMIT,
                ErrorClassifier.classify(new SdkStatusFieldException(429)).type());
        assertEquals(
                ErrorType.UPSTREAM,
                ErrorClassifier.classify(new NestedResponseException(new FakeResponse(503)))
                        .type());
        assertEquals(
                ErrorType.INVALID_REQUEST,
                ErrorClassifier.classify(
                                new NestedCodeResponseException(new FakeOkHttpResponse(422)))
                        .type());
        assertEquals(
                ErrorType.RATE_LIMIT,
                ErrorClassifier.classify(
                                new WrappedStatusObjectException(new FakeHttpStatusCode(429)))
                        .type());
        // Gemini ApiException exposes HTTP status via code() while status() returns a string name.
        assertEquals(
                ErrorType.RATE_LIMIT,
                ErrorClassifier.classify(
                                new ModelException(
                                        "gemini failed",
                                        new GeminiLikeApiException(429, "RESOURCE_EXHAUSTED")))
                        .type());
        // Public interface implemented by a non-public class and by a public class nested inside a
        // private enclosing class (mirrors unexported JPMS implementations of HttpResponse).
        assertEquals(
                ErrorType.PERMISSION,
                ErrorClassifier.classify(
                                new JdkHttpResponseException(new PackagePrivateHttpResponse(403)))
                        .type());
        assertEquals(
                ErrorType.UPSTREAM,
                ErrorClassifier.classify(
                                new JdkHttpResponseException(
                                        new PrivateEnclosing.PublicHttpResponseImpl(502)))
                        .type());
        // Throwing status getter must not abort fallback to the remaining cause chain.
        assertEquals(
                ErrorType.UPSTREAM,
                ErrorClassifier.classify(
                                new ThrowingStatusGetterException(
                                        new StubModelHttpException("503", 503)))
                        .type());
        // MCP SDK exposes HTTP status via getResponseInfo().statusCode().
        assertEquals(
                ErrorType.AUTHENTICATION,
                ErrorClassifier.classify(new McpLikeAuthException(new FakeResponseInfo(401)))
                        .type());
        assertEquals(
                ErrorType.PERMISSION,
                ErrorClassifier.classifySetup(new McpLikeAuthException(new FakeResponseInfo(403)))
                        .type());
        // DashScope SDK exposes HTTP status via getStatus().getStatusCode().
        assertEquals(
                ErrorType.AUTHENTICATION,
                ErrorClassifier.classify(new DashScopeLikeApiException(new FakeSdkStatus(401)))
                        .type());
        assertEquals(
                ErrorType.PERMISSION,
                ErrorClassifier.classify(new DashScopeLikeApiException(new FakeSdkStatus(403)))
                        .type());
        assertEquals(
                ErrorType.RATE_LIMIT,
                ErrorClassifier.classify(new DashScopeLikeApiException(new FakeSdkStatus(429)))
                        .type());
        assertEquals(
                ErrorType.UPSTREAM,
                ErrorClassifier.classifySetup(new DashScopeLikeApiException(new FakeSdkStatus(503)))
                        .type());
        // Boolean status fields/methods on an outer wrapper must not shadow an inner HTTP status.
        assertEquals(
                ErrorType.RATE_LIMIT,
                ErrorClassifier.classify(
                                new BooleanStatusException(
                                        true, new StubModelHttpException("429", 429)))
                        .type());
        assertEquals(
                ErrorType.RATE_LIMIT,
                ErrorClassifier.classify(
                                new BooleanStatusMethodException(
                                        new StubModelHttpException("429", 429)))
                        .type());
    }

    @Test
    void readsHttpRetryResponseCode() {
        HttpRetryException failure = new HttpRetryException("authentication required", 401);
        assertEquals(ErrorType.AUTHENTICATION, ErrorClassifier.classify(failure).type());
    }

    @Test
    void readsCodesOnStatusObjectsWithoutTreatingBusinessCodesAsHttp() {
        var response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.FORBIDDEN);
        var handshake = new WebSocketClientHandshakeException("denied", response);
        assertEquals(ErrorType.PERMISSION, ErrorClassifier.classify(handshake).type());

        var status = new StatusBuilder().withCode(429).build();
        var limited = new KubernetesClientException("limited", 429, status);
        assertEquals(ErrorType.RATE_LIMIT, ErrorClassifier.classifySetup(limited).type());

        class BusinessFailure extends RuntimeException {
            public int getCode() {
                return 429;
            }
        }
        assertEquals(ErrorType.UNKNOWN, ErrorClassifier.classify(new BusinessFailure()).type());
    }

    @Test
    void classifiesRealMcpSyncAndAsyncAuthorizationFailures() throws Exception {
        AtomicInteger status = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    try (exchange) {
                        exchange.getRequestBody().readAllBytes();
                        byte[] body =
                                "{\"error\":\"private-mcp-detail\"}"
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(status.get(), body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            Duration timeout = Duration.ofSeconds(8);
            for (int code : new int[] {401, 403}) {
                status.set(code);
                ErrorType expected = code == 401 ? ErrorType.AUTHENTICATION : ErrorType.PERMISSION;
                for (boolean sync : new boolean[] {true, false}) {
                    var builder =
                            McpClientBuilder.create("fixture")
                                    .streamableHttpTransport(url)
                                    .initializationTimeout(timeout);
                    try (var client =
                            sync ? builder.buildSync() : builder.buildAsync().block(timeout)) {
                        RuntimeException failure =
                                assertThrows(
                                        RuntimeException.class,
                                        () -> client.initialize().block(timeout));
                        ErrorInfo normal = ErrorClassifier.classify(failure);
                        ErrorInfo setup = ErrorClassifier.classifySetup(failure);
                        assertEquals(expected, normal.type());
                        assertEquals(expected, setup.type());
                        assertFalse(normal.message().contains("private-mcp-detail"));
                    }
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void doesNotMisclassifyLocalInvalidUriOrClosedFileChannelAsConnection(@TempDir Path tempDir)
            throws Exception {
        for (HttpTransport transport :
                List.of(
                        JdkHttpTransport.builder().build(),
                        new ReactorNettyHttpTransport(HttpTransportConfig.defaults()))) {
            try {
                RuntimeException badUrl =
                        assertThrows(
                                RuntimeException.class,
                                () ->
                                        transport.execute(
                                                io.agentscope.core.model.transport.HttpRequest
                                                        .builder()
                                                        .url("http://[invalid-config")
                                                        .build()));
                assertEquals(ErrorType.UNKNOWN, ErrorClassifier.classify(badUrl).type());
                assertEquals(ErrorType.SETUP, ErrorClassifier.classifySetup(badUrl).type());
            } finally {
                transport.close();
            }
        }

        HttpTransportException malformedUrl =
                new HttpTransportException(
                        "Invalid URL", new MalformedURLException("unknown protocol"));
        assertEquals(ErrorType.UNKNOWN, ErrorClassifier.classify(malformedUrl).type());
        assertEquals(ErrorType.SETUP, ErrorClassifier.classifySetup(malformedUrl).type());

        Path file = Files.createTempFile(tempDir, "closed-channel", ".txt");
        try (FileChannel channel = FileChannel.open(file)) {
            channel.close();
            ClosedChannelException closed =
                    assertThrows(ClosedChannelException.class, channel::size);
            assertEquals(ErrorType.UNKNOWN, ErrorClassifier.classify(closed).type());
            assertEquals(ErrorType.SETUP, ErrorClassifier.classifySetup(closed).type());
            assertEquals(
                    ErrorType.INTERNAL,
                    ErrorClassifier.classify(new DeveloperOrientedException("local io", closed))
                            .type());
            assertEquals(
                    ErrorType.INTERNAL,
                    ErrorClassifier.classifySetup(
                                    new DeveloperOrientedException("local io", closed))
                            .type());
        }

        // ClosedChannelException inside a real transport exception still classifies as CONNECTION.
        assertEquals(
                ErrorType.CONNECTION,
                ErrorClassifier.classify(
                                new HttpTransportException(
                                        "stream closed", new ClosedChannelException()))
                        .type());
    }

    @Test
    void rejectsBooleanStatusFieldsAndNonErrorStatusNumbers() {
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new BooleanStatusException(true)).type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new BooleanStatusMethodException()).type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new DashScopeLikeApiException(new FakeSdkStatus(200)))
                        .type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new DashScopeLikeApiException(new FakeBooleanSdkStatus()))
                        .type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new SdkStatusCodeMethodException(0)).type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new SdkStatusCodeMethodException(-1)).type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new SdkStatusCodeMethodException(200)).type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new SdkStatusCodeMethodException(302)).type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new SdkStatusCodeMethodException(399)).type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new SdkStatusCodeMethodException(600)).type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new GeminiLikeApiException(14, "UNAVAILABLE")).type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new GeminiLikeApiException(10001, "CUSTOM")).type());
        assertEquals(
                ErrorType.UNKNOWN,
                ErrorClassifier.classify(new StaticStatusFieldException()).type());
    }

    @Test
    void fallsThroughWhenModelHttpExceptionHasNullStatusCode() {
        StubModelHttpException noStatus =
                new StubModelHttpException(
                        "stream interrupted", null, new SocketTimeoutException());
        assertEquals(ErrorType.CONNECTION, ErrorClassifier.classify(noStatus).type());
    }

    @Test
    void continuesToTheCauseWhenAModelStatusAccessorFails() {
        class ProviderFailure extends RuntimeException implements ModelHttpException {
            @Override
            public Integer getStatusCode() {
                throw new IllegalStateException("broken provider getter");
            }
        }
        Throwable failure = new ProviderFailure().initCause(new StubModelHttpException("401", 401));
        assertEquals(ErrorType.AUTHENTICATION, ErrorClassifier.classify(failure).type());
    }

    @Test
    void classifiesStandardNetworkAndTimeoutExceptions() {
        List<Throwable> networkErrors =
                List.of(
                        new TimeoutException("timed out"),
                        new ConnectException("refused"),
                        new SocketTimeoutException("read timeout"),
                        new UnknownHostException("api.example.internal"),
                        new HttpTimeoutException("request timed out"),
                        new SSLException("handshake failed"));

        for (Throwable error : networkErrors) {
            ErrorInfo info = ErrorClassifier.classify(new ModelException("wrap", error));
            assertEquals(ErrorType.CONNECTION, info.type(), "Expected CONNECTION for " + error);
            assertFalse(info.message().contains("api.example.internal"));
        }
    }

    @Test
    void classifiesProviderTransportExceptionClassNamesAcrossHierarchy() {
        assertEquals(
                ErrorType.CONNECTION,
                ErrorClassifier.classifySetup(new NoHttpResponseException("no response")).type());
        assertEquals(
                ErrorType.CONNECTION, ErrorClassifier.classify(new APIConnectionError()).type());
        assertEquals(
                ErrorType.CONNECTION, ErrorClassifier.classify(new SubTransportError()).type());
        assertEquals(
                ErrorType.CONNECTION, ErrorClassifier.classify(new OpenAIIoException()).type());
        assertEquals(
                ErrorType.CONNECTION, ErrorClassifier.classify(new AnthropicIoException()).type());
        assertEquals(ErrorType.CONNECTION, ErrorClassifier.classify(new GenAiIOException()).type());
        assertEquals(
                ErrorType.CONNECTION,
                ErrorClassifier.classify(new PrematureCloseException()).type());
    }

    @Test
    void classifiesDeveloperOrientedExceptionsAsInternalUnlessHigherPriorityCauseExists() {
        class CustomFrameworkError extends DeveloperOrientedException {
            CustomFrameworkError(String message) {
                super(message);
            }

            CustomFrameworkError(String message, Throwable cause) {
                super(message, cause);
            }
        }

        ErrorInfo direct = ErrorClassifier.classify(new CustomFrameworkError("internal secret"));
        assertEquals(ErrorType.INTERNAL, direct.type());
        assertFalse(direct.message().contains("internal secret"));

        ErrorInfo wrapped =
                ErrorClassifier.classify(
                        new CompletionException("outer", new CustomFrameworkError("inner")));
        assertEquals(ErrorType.INTERNAL, wrapped.type());

        ErrorInfo withHttpCause =
                ErrorClassifier.classify(
                        new CustomFrameworkError("wrap", new StubModelHttpException("401", 401)));
        assertEquals(ErrorType.AUTHENTICATION, withHttpCause.type());

        ErrorInfo withNetworkCause =
                ErrorClassifier.classify(
                        new CustomFrameworkError("wrap", new SocketTimeoutException("timed out")));
        assertEquals(ErrorType.CONNECTION, withNetworkCause.type());

        CompositeAgentException compositeInternal =
                new CompositeAgentException(
                        "multi-agent internal",
                        List.of(
                                new CompositeAgentException.AgentExceptionInfo(
                                        "a1", "first", new RuntimeException("generic")),
                                new CompositeAgentException.AgentExceptionInfo(
                                        "a2", "second", new CustomFrameworkError("bug"))));
        assertEquals(ErrorType.INTERNAL, ErrorClassifier.classify(compositeInternal).type());

        ErrorInfo agentError = ErrorClassifier.classify(new AgentOrientedException("retry me"));
        assertEquals(ErrorType.UNKNOWN, agentError.type());
    }

    @Test
    void walksCompositeAgentExceptionSuppressedAndDeepChainsWithPrimaryPrecedence() {
        CompositeAgentException composite =
                new CompositeAgentException(
                        "multi-agent failure",
                        List.of(
                                new CompositeAgentException.AgentExceptionInfo(
                                        "a1", "first", new RuntimeException("generic")),
                                new CompositeAgentException.AgentExceptionInfo(
                                        "a2",
                                        "second",
                                        new ModelException(
                                                "deep", new StubModelHttpException("429", 429)))));
        assertEquals(ErrorType.RATE_LIMIT, ErrorClassifier.classify(composite).type());

        // Suppressed failure on an earlier composite member must not shadow a sibling's primary
        // cause.
        RuntimeException memberWithSuppressed500 = new RuntimeException("member1");
        memberWithSuppressed500.addSuppressed(new HttpTransportException("save failed", 500, ""));
        CompositeAgentException compositePrecedence =
                new CompositeAgentException(
                        "multi-agent precedence",
                        List.of(
                                new CompositeAgentException.AgentExceptionInfo(
                                        "a1", "first", memberWithSuppressed500),
                                new CompositeAgentException.AgentExceptionInfo(
                                        "a2", "second", new StubModelHttpException("401", 401))));
        assertEquals(
                ErrorType.AUTHENTICATION, ErrorClassifier.classify(compositePrecedence).type());

        // Reactor Exceptions.multiple stores peers as suppressed exceptions; a peer's nested
        // suppressed failure must not shadow another peer's primary cause.
        RuntimeException peer1 = new RuntimeException("peer1");
        peer1.addSuppressed(new HttpTransportException("cleanup", 500, ""));
        Throwable reactorMultiple =
                Exceptions.multiple(peer1, new StubModelHttpException("403", 403));
        assertEquals(ErrorType.PERMISSION, ErrorClassifier.classify(reactorMultiple).type());

        // Primary cause (HTTP, CONNECTION, or INTERNAL) must win over secondary cleanup failures
        // attached via addSuppressed.
        RuntimeException primaryHttp =
                new ModelException("api failed", new StubModelHttpException("bad key", 401));
        primaryHttp.addSuppressed(new HttpTransportException("state save failed", 500, "db error"));
        assertEquals(ErrorType.AUTHENTICATION, ErrorClassifier.classify(primaryHttp).type());

        RuntimeException primaryNetwork =
                new ModelException("timeout", new SocketTimeoutException());
        primaryNetwork.addSuppressed(new HttpTransportException("state save failed", 500, "db"));
        assertEquals(ErrorType.CONNECTION, ErrorClassifier.classify(primaryNetwork).type());

        RuntimeException primaryInternal = new DeveloperOrientedException("framework bug");
        primaryInternal.addSuppressed(new HttpTransportException("state save failed", 500, "db"));
        assertEquals(ErrorType.INTERNAL, ErrorClassifier.classify(primaryInternal).type());

        // Deep cause chain verifies iterative traversal without recursion limits.
        Throwable deep = new StubModelHttpException("deep 429", 429);
        for (int i = 0; i < 64; i++) {
            deep = new RuntimeException("layer-" + i, deep);
        }
        assertEquals(ErrorType.RATE_LIMIT, ErrorClassifier.classify(deep).type());
    }

    @Test
    void reactorPeersArePrimaryEvenWhenTheWrapperHasASuppressedSaveFailure() {
        Throwable peers =
                Exceptions.multiple(new RuntimeException(), new StubModelHttpException("401", 401));
        ModelException failure = new ModelException("model failed", peers);
        failure.addSuppressed(new HttpTransportException("state save failed", 500, ""));

        assertEquals(ErrorType.AUTHENTICATION, ErrorClassifier.classify(failure).type());
        assertEquals(
                ErrorType.AUTHENTICATION,
                ErrorClassifier.classifySetup(new DeveloperOrientedException("wrapped", peers))
                        .type());
    }

    @Test
    void guardsAgainstCyclicCausesAndSuppressedGraphs() {
        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b");
        a.addSuppressed(b);
        b.addSuppressed(a);
        assertEquals(ErrorType.UNKNOWN, ErrorClassifier.classify(a).type());

        // Direct cyclic getCause() graph.
        CyclicCauseException c1 = new CyclicCauseException("c1");
        CyclicCauseException c2 = new CyclicCauseException("c2");
        c1.setCyclicCause(c2);
        c2.setCyclicCause(c1);
        assertEquals(ErrorType.UNKNOWN, ErrorClassifier.classify(c1).type());

        RuntimeException cycleWithStatus = new RuntimeException("outer");
        RuntimeException inner =
                new RuntimeException("inner", new StubModelHttpException("503", 503));
        cycleWithStatus.addSuppressed(inner);
        inner.addSuppressed(cycleWithStatus);
        assertEquals(ErrorType.UPSTREAM, ErrorClassifier.classify(cycleWithStatus).type());
    }

    @Test
    void classifySetupMapsUnknownToSetupWhilePreservingKnownClassifications() {
        ErrorInfo setupFallback =
                ErrorClassifier.classifySetup(new IllegalStateException("bad cfg"));
        assertEquals(ErrorType.SETUP, setupFallback.type());
        assertEquals(ErrorClassifier.genericMessage(ErrorType.SETUP), setupFallback.message());
        assertFalse(setupFallback.message().contains("bad cfg"));

        assertEquals(ErrorType.SETUP, ErrorClassifier.classifySetup(null).type());
        assertEquals(ErrorType.UNKNOWN, ErrorClassifier.classify(null).type());

        assertEquals(
                ErrorType.AUTHENTICATION,
                ErrorClassifier.classifySetup(new StubModelHttpException("401", 401)).type());
        assertEquals(
                ErrorType.CONNECTION,
                ErrorClassifier.classifySetup(new ConnectException("refused")).type());
        assertEquals(
                ErrorType.INTERNAL,
                ErrorClassifier.classifySetup(new DeveloperOrientedException("bug")).type());
    }

    @ParameterizedTest
    @EnumSource(ErrorType.class)
    void everyErrorTypeHasNonBlankGenericMessage(ErrorType type) {
        String msg = ErrorClassifier.genericMessage(type);
        assertNotNull(msg);
        assertFalse(msg.isBlank());
    }

    @Test
    void genericMessageRejectsNull() {
        assertThrows(NullPointerException.class, () -> ErrorClassifier.genericMessage(null));
    }

    private static final class CyclicCauseException extends RuntimeException {
        private Throwable cyclicCause;

        CyclicCauseException(String message) {
            super(message);
        }

        void setCyclicCause(Throwable cyclicCause) {
            this.cyclicCause = cyclicCause;
        }

        @Override
        public synchronized Throwable getCause() {
            return cyclicCause;
        }
    }

    private static final class StubModelHttpException extends RuntimeException
            implements ModelHttpException {
        private final Integer statusCode;

        StubModelHttpException(String message, Integer statusCode) {
            super(message);
            this.statusCode = statusCode;
        }

        StubModelHttpException(String message, Integer statusCode, Throwable cause) {
            super(message, cause);
            this.statusCode = statusCode;
        }

        @Override
        public Integer getStatusCode() {
            return statusCode;
        }
    }

    private static final class SdkStatusCodeMethodException extends RuntimeException {
        private final int status;

        SdkStatusCodeMethodException(int status) {
            super("sdk error");
            this.status = status;
        }

        public int statusCode() {
            return status;
        }
    }

    private static final class SdkStatusMethodException extends RuntimeException {
        private final int status;

        SdkStatusMethodException(int status) {
            super("sdk error");
            this.status = status;
        }

        public int getStatus() {
            return status;
        }
    }

    private static final class SdkStatusFieldException extends RuntimeException {
        public final int status_code;

        SdkStatusFieldException(int statusCode) {
            super("sdk error");
            this.status_code = statusCode;
        }
    }

    private static final class GeminiLikeApiException extends RuntimeException {
        private final int code;
        private final String status;

        GeminiLikeApiException(int code, String status) {
            super("gemini error");
            this.code = code;
            this.status = status;
        }

        public int code() {
            return code;
        }

        public String status() {
            return status;
        }
    }

    private static class PackagePrivateHttpResponse implements HttpResponse<String> {
        private final int statusCode;

        PackagePrivateHttpResponse(int statusCode) {
            this.statusCode = statusCode;
        }

        @Override
        public int statusCode() {
            return statusCode;
        }

        @Override
        public HttpRequest request() {
            return null;
        }

        @Override
        public Optional<HttpResponse<String>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of(), (a, b) -> true);
        }

        @Override
        public String body() {
            return "";
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return URI.create("https://example.com");
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }

    private static final class PrivateEnclosing {
        public static final class PublicHttpResponseImpl extends PackagePrivateHttpResponse {
            PublicHttpResponseImpl(int statusCode) {
                super(statusCode);
            }
        }
    }

    private static final class JdkHttpResponseException extends RuntimeException {
        private final HttpResponse<String> response;

        JdkHttpResponseException(HttpResponse<String> response) {
            super("http response error");
            this.response = response;
        }

        public HttpResponse<String> getResponse() {
            return response;
        }
    }

    private static final class ThrowingStatusGetterException extends RuntimeException {
        ThrowingStatusGetterException(Throwable cause) {
            super("throwing getter", cause);
        }

        public int getStatusCode() {
            throw new IllegalStateException("broken getter");
        }
    }

    private static final class FakeResponse {
        private final int statusCode;

        FakeResponse(int statusCode) {
            this.statusCode = statusCode;
        }

        public int getStatusCode() {
            return statusCode;
        }
    }

    private static final class NestedResponseException extends RuntimeException {
        private final FakeResponse response;

        NestedResponseException(FakeResponse response) {
            super("response error");
            this.response = response;
        }

        public FakeResponse getResponse() {
            return response;
        }
    }

    private static final class FakeOkHttpResponse {
        private final int code;

        FakeOkHttpResponse(int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }
    }

    private static final class NestedCodeResponseException extends RuntimeException {
        public final FakeOkHttpResponse response;

        NestedCodeResponseException(FakeOkHttpResponse response) {
            super("response code error");
            this.response = response;
        }
    }

    private static final class FakeHttpStatusCode {
        private final int code;

        FakeHttpStatusCode(int code) {
            this.code = code;
        }

        public int value() {
            return code;
        }
    }

    private static final class WrappedStatusObjectException extends RuntimeException {
        private final FakeHttpStatusCode statusCode;

        WrappedStatusObjectException(FakeHttpStatusCode statusCode) {
            super("wrapped status");
            this.statusCode = statusCode;
        }

        public FakeHttpStatusCode getStatusCode() {
            return statusCode;
        }
    }

    private static final class BooleanStatusException extends RuntimeException {
        public final boolean statusCode;

        BooleanStatusException(boolean statusCode) {
            super("boolean status");
            this.statusCode = statusCode;
        }

        BooleanStatusException(boolean statusCode, Throwable cause) {
            super("boolean status", cause);
            this.statusCode = statusCode;
        }
    }

    private static final class BooleanStatusMethodException extends RuntimeException {
        BooleanStatusMethodException() {
            super("boolean status method");
        }

        BooleanStatusMethodException(Throwable cause) {
            super("boolean status method", cause);
        }

        public boolean getStatus() {
            return true;
        }
    }

    private static final class FakeResponseInfo {
        private final int statusCode;

        FakeResponseInfo(int statusCode) {
            this.statusCode = statusCode;
        }

        public int statusCode() {
            return statusCode;
        }
    }

    private static final class McpLikeAuthException extends RuntimeException {
        private final FakeResponseInfo responseInfo;

        McpLikeAuthException(FakeResponseInfo responseInfo) {
            super("mcp auth failed");
            this.responseInfo = responseInfo;
        }

        public FakeResponseInfo getResponseInfo() {
            return responseInfo;
        }
    }

    private static final class FakeSdkStatus {
        private final int statusCode;

        FakeSdkStatus(int statusCode) {
            this.statusCode = statusCode;
        }

        public int getStatusCode() {
            return statusCode;
        }
    }

    private static final class FakeBooleanSdkStatus {
        public boolean getStatusCode() {
            return true;
        }
    }

    private static final class DashScopeLikeApiException extends RuntimeException {
        private final Object status;

        DashScopeLikeApiException(Object status) {
            super("dashscope api error");
            this.status = status;
        }

        public Object getStatus() {
            return status;
        }
    }

    private static final class StaticStatusFieldException extends RuntimeException {
        public static final int statusCode = 500;
    }

    private static class TransportError extends RuntimeException {}

    private static final class SubTransportError extends TransportError {}

    private static final class APIConnectionError extends RuntimeException {}

    private static final class OpenAIIoException extends RuntimeException {}

    private static final class AnthropicIoException extends RuntimeException {}

    private static final class GenAiIOException extends RuntimeException {}

    private static final class PrematureCloseException extends RuntimeException {}
}
