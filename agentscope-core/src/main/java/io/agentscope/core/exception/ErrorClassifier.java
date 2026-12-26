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

import io.agentscope.core.model.ModelHttpException;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.model.transport.websocket.WebSocketTransportException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.MalformedURLException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;
import reactor.core.Exceptions;

/**
 * Provider-agnostic classifier that maps fatal reply exceptions into sanitized, UI-facing {@link
 * ErrorInfo} values.
 *
 * <p>Classification inspects the entire {@link Throwable} graph — primary cause chains, {@link
 * CompositeAgentException} members, and suppressed exceptions (with cycle guarding) — using HTTP
 * status codes, standard network/timeout types, and transport exception class names without
 * importing any provider SDK into {@code agentscope-core}.
 *
 * <p>Primary cause chains include members of {@link CompositeAgentException} and Reactor multiple
 * errors. They are classified before ordinary suppressed exceptions so secondary cleanup failures
 * attached via {@code addSuppressed} do not shadow the primary failure cause.
 *
 * <p>Returned {@link ErrorInfo#message()} values are fixed generic descriptions per {@link
 * ErrorType}; raw exception messages are never copied to the UI payload so credentials, internal
 * URLs, and stack details cannot leak.
 */
public final class ErrorClassifier {

    private static final String[] STATUS_METHOD_NAMES = {
        "getStatusCode",
        "statusCode",
        "getStatus",
        "status",
        "getRawStatusCode",
        "responseCode",
        "code"
    };

    private static final String[] RESPONSE_STATUS_METHOD_NAMES = {
        "getStatusCode", "statusCode", "getStatus", "status", "code"
    };

    private static final String[] STATUS_FIELD_NAMES = {"statusCode", "status_code", "status"};

    private static final String[] RESPONSE_METHOD_NAMES = {
        "getResponse", "response", "getResponseInfo", "responseInfo"
    };

    private static final String[] STATUS_WRAPPER_METHOD_NAMES = {
        "value", "getStatusCode", "statusCode", "code", "getCode"
    };

    private static final String[] RESPONSE_FIELD_NAMES = {"response"};

    private static final Set<String> NETWORK_EXCEPTION_NAMES =
            Set.of(
                    "TransportError",
                    "APIConnectionError",
                    "APITimeoutError",
                    "ClientConnectionError",
                    "ClientConnectorError",
                    "OpenAIIoException",
                    "AnthropicIoException",
                    "GenAiIOException",
                    "ConnectTimeoutException",
                    "ReadTimeoutException",
                    "WriteTimeoutException",
                    "PrematureCloseException",
                    "ConnectionClosedException",
                    "NoHttpResponseException");

    private static final Map<ErrorType, String> GENERIC_MESSAGES = createGenericMessages();

    private ErrorClassifier() {}

    /**
     * Classifies a fatal reply exception into a structured, UI-safe {@link ErrorInfo}.
     *
     * @param error the exception that terminated the reply (may be {@code null})
     * @return structured error classification with a generic UI-safe message
     */
    public static ErrorInfo classify(Throwable error) {
        ErrorType type = classifyType(error);
        return new ErrorInfo(type, genericMessage(type));
    }

    /**
     * Classifies a failure that occurred before the agent reply started (for example during model
     * resolution, initial state loading, or setup hooks).
     *
     * <p>Applies the same rules as {@link #classify(Throwable)}, except that unclassified failures
     * map to {@link ErrorType#SETUP} instead of {@link ErrorType#UNKNOWN}.
     *
     * @param error the exception raised while preparing the reply (may be {@code null})
     * @return structured error classification with a generic UI-safe message
     */
    public static ErrorInfo classifySetup(Throwable error) {
        ErrorInfo info = classify(error);
        if (info.type() == ErrorType.UNKNOWN) {
            return new ErrorInfo(ErrorType.SETUP, genericMessage(ErrorType.SETUP));
        }
        return info;
    }

    /**
     * Classifies a fatal exception into an {@link ErrorType}.
     *
     * @param error the exception to classify (may be {@code null})
     * @return the resolved {@link ErrorType}
     */
    public static ErrorType classifyType(Throwable error) {
        if (error == null) {
            return ErrorType.UNKNOWN;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> waveRoots = new ArrayDeque<>();
        waveRoots.add(error);

        while (!waveRoots.isEmpty()) {
            List<Throwable> waveCauses = new ArrayList<>();
            Deque<Throwable> nextSuppressedWave = new ArrayDeque<>();
            collectPrimaryWave(waveRoots, visited, waveCauses, nextSuppressedWave);

            ErrorType type = classifyCauses(waveCauses);
            if (type != ErrorType.UNKNOWN) {
                return type;
            }
            waveRoots = nextSuppressedWave;
        }
        return ErrorType.UNKNOWN;
    }

    /**
     * Returns the fixed, UI-safe generic message for the given {@link ErrorType}.
     *
     * @param type the error type (must not be {@code null})
     * @return sanitized generic description
     */
    public static String genericMessage(ErrorType type) {
        Objects.requireNonNull(type, "type must not be null");
        return GENERIC_MESSAGES.get(type);
    }

    private static ErrorType classifyCauses(List<Throwable> causes) {
        Integer status = extractStatus(causes);
        if (status != null) {
            return mapHttpStatus(status);
        }

        if (isNetworkError(causes)) {
            return ErrorType.CONNECTION;
        }

        for (Throwable cause : causes) {
            if (cause instanceof DeveloperOrientedException) {
                return ErrorType.INTERNAL;
            }
        }

        return ErrorType.UNKNOWN;
    }

    private static ErrorType mapHttpStatus(int status) {
        return switch (status) {
            case 401 -> ErrorType.AUTHENTICATION;
            case 403 -> ErrorType.PERMISSION;
            case 429 -> ErrorType.RATE_LIMIT;
            case 400, 404, 422 -> ErrorType.INVALID_REQUEST;
            default -> status >= 500 ? ErrorType.UPSTREAM : ErrorType.INVALID_REQUEST;
        };
    }

    /**
     * Iteratively expands primary causes and composite members, queueing ordinary suppressed
     * exceptions into {@code nextSuppressed} for the next wave.
     */
    private static void collectPrimaryWave(
            Deque<Throwable> roots,
            Set<Throwable> visited,
            List<Throwable> out,
            Deque<Throwable> nextSuppressed) {
        Deque<Throwable> stack = new ArrayDeque<>();
        List<Throwable> initialRoots = new ArrayList<>(roots);
        for (int i = initialRoots.size() - 1; i >= 0; i--) {
            stack.push(initialRoots.get(i));
        }

        while (!stack.isEmpty()) {
            Throwable current = stack.pop();
            if (!visited.add(current)) {
                continue;
            }
            out.add(current);

            // Push cause before composite members so composite members are explored first.
            Throwable cause = current.getCause();
            if (cause != null) {
                stack.push(cause);
            }
            // Reactor stores peer failures in the suppressed array alongside assembly tracebacks.
            if (Exceptions.isMultiple(current)) {
                List<Throwable> peers = Exceptions.unwrapMultipleExcludingTracebacks(current);
                for (int i = peers.size() - 1; i >= 0; i--) {
                    stack.push(peers.get(i));
                }
            } else {
                Collections.addAll(nextSuppressed, current.getSuppressed());
            }
            if (current instanceof CompositeAgentException composite) {
                List<CompositeAgentException.AgentExceptionInfo> members = composite.getCauses();
                for (int i = members.size() - 1; i >= 0; i--) {
                    CompositeAgentException.AgentExceptionInfo info = members.get(i);
                    if (info != null && info.throwable() != null) {
                        stack.push(info.throwable());
                    }
                }
            }
        }
    }

    private static Integer extractStatus(List<Throwable> causes) {
        for (Throwable exc : causes) {
            Integer status = extractStatusFromThrowable(exc);
            if (status != null) {
                return status;
            }
        }
        return null;
    }

    private static Integer extractStatusFromThrowable(Throwable exc) {
        Integer direct = readStatusFromObject(exc, STATUS_METHOD_NAMES);
        if (direct != null) {
            return direct;
        }

        for (String methodName : RESPONSE_METHOD_NAMES) {
            Object response = invokeZeroArgMethod(exc, methodName);
            if (response != null && response != exc) {
                Integer status = readStatusFromObject(response, RESPONSE_STATUS_METHOD_NAMES);
                if (status != null) {
                    return status;
                }
            }
        }
        for (String fieldName : RESPONSE_FIELD_NAMES) {
            Object response = readPublicField(exc, fieldName);
            if (response != null && response != exc) {
                Integer status = readStatusFromObject(response, RESPONSE_STATUS_METHOD_NAMES);
                if (status != null) {
                    return status;
                }
            }
        }
        return null;
    }

    private static Integer readStatusFromObject(Object target, String[] methodNames) {
        for (String methodName : methodNames) {
            Object raw = readStatusMethod(target, methodName);
            Integer status = extractStatusValue(raw);
            if (status != null) {
                return status;
            }
        }
        for (String fieldName : STATUS_FIELD_NAMES) {
            Object raw = readPublicField(target, fieldName);
            Integer status = extractStatusValue(raw);
            if (status != null) {
                return status;
            }
        }
        return null;
    }

    private static Object readStatusMethod(Object target, String methodName) {
        if ("getStatusCode".equals(methodName)) {
            try {
                if (target instanceof ModelHttpException model) {
                    return model.getStatusCode();
                }
                if (target instanceof HttpTransportException transport) {
                    return transport.getStatusCode();
                }
            } catch (RuntimeException ignored) {
                // A failing provider accessor must not hide a status further down the cause chain.
                return null;
            }
        }
        return invokeZeroArgMethod(target, methodName);
    }

    private static Integer extractStatusValue(Object raw) {
        Integer direct = asHttpErrorStatus(raw);
        if (direct != null) {
            return direct;
        }
        if (raw == null
                || raw instanceof Boolean
                || raw instanceof Number
                || raw instanceof CharSequence) {
            return null;
        }
        // Read getCode() only on a status object. An exception's own getCode() may be a business
        // code.
        for (String methodName : STATUS_WRAPPER_METHOD_NAMES) {
            Integer nested = asHttpErrorStatus(invokeZeroArgMethod(raw, methodName));
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private static Integer asHttpErrorStatus(Object value) {
        // Accepts integral 4xx/5xx HTTP status codes only; rejects Boolean, non-integral types,
        // unset sentinels (0 / -1), and non-error statuses (e.g. 200).
        int code;
        if (value instanceof Integer i) {
            code = i;
        } else if (value instanceof Short s) {
            code = s;
        } else if (value instanceof Long l && l >= 400L && l < 600L) {
            code = l.intValue();
        } else {
            return null;
        }
        return (code >= 400 && code < 600) ? code : null;
    }

    private static Object invokeZeroArgMethod(Object target, String methodName) {
        try {
            Method method = findAccessibleMethod(target, methodName);
            if (method == null) {
                return null;
            }
            try {
                return method.invoke(target);
            } catch (IllegalAccessException e) {
                if (method.trySetAccessible()) {
                    return method.invoke(target);
                }
                return null;
            }
        } catch (ReflectiveOperationException | SecurityException e) {
            return null;
        }
    }

    /**
     * Finds a non-static, non-void zero-arg method, preferring an accessible declaration on a
     * superclass or interface ({@link Method#canAccess(Object)}) so invocation succeeds under Java
     * 17 strong encapsulation even when the runtime class is {@code public} in an unexported module
     * package (for example {@code jdk.internal.net.http.HttpResponseImpl}).
     */
    private static Method findAccessibleMethod(Object target, String methodName) {
        try {
            Method direct = target.getClass().getMethod(methodName);
            if (Modifier.isStatic(direct.getModifiers()) || direct.getReturnType() == void.class) {
                return null;
            }
            if (direct.canAccess(target)) {
                return direct;
            }
            Method accessibleSuper = findAccessibleSuperMethod(target, methodName);
            return accessibleSuper != null ? accessibleSuper : direct;
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static Method findAccessibleSuperMethod(Object target, String methodName) {
        Deque<Class<?>> queue = new ArrayDeque<>();
        Set<Class<?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        queue.add(target.getClass());
        while (!queue.isEmpty()) {
            Class<?> current = queue.poll();
            if (!visited.add(current)) {
                continue;
            }
            try {
                Method candidate = current.getDeclaredMethod(methodName);
                if (!Modifier.isStatic(candidate.getModifiers())
                        && candidate.getReturnType() != void.class
                        && candidate.canAccess(target)) {
                    return candidate;
                }
            } catch (NoSuchMethodException ignored) {
                // Continue walking superclasses and interfaces.
            }
            Class<?> superClass = current.getSuperclass();
            if (superClass != null && superClass != Object.class) {
                queue.add(superClass);
            }
            Collections.addAll(queue, current.getInterfaces());
        }
        return null;
    }

    private static Object readPublicField(Object target, String fieldName) {
        try {
            Field field = target.getClass().getField(fieldName);
            if (Modifier.isStatic(field.getModifiers())) {
                return null;
            }
            try {
                return field.get(target);
            } catch (IllegalAccessException e) {
                if (field.trySetAccessible()) {
                    return field.get(target);
                }
                return null;
            }
        } catch (ReflectiveOperationException | SecurityException e) {
            return null;
        }
    }

    private static boolean isNetworkError(List<Throwable> causes) {
        for (Throwable exc : causes) {
            if (exc instanceof TimeoutException
                    || exc instanceof SocketTimeoutException
                    || exc instanceof UnknownHostException
                    || exc instanceof SocketException
                    || exc instanceof HttpTimeoutException
                    || exc instanceof SSLException
                    || exc instanceof UnresolvedAddressException) {
                return true;
            }
            if (exc instanceof WebSocketTransportException && !hasLocalUriSyntaxError(exc)) {
                return true;
            }
            if (exc instanceof HttpTransportException hte
                    && !hte.isHttpError()
                    && !hasLocalUriSyntaxError(hte)) {
                return true;
            }
            if (matchesNetworkClassName(exc.getClass())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasLocalUriSyntaxError(Throwable root) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = root.getCause();
        while (current != null && visited.add(current)) {
            if (current instanceof URISyntaxException || current instanceof MalformedURLException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean matchesNetworkClassName(Class<?> clazz) {
        for (Class<?> current = clazz;
                current != null && current != Object.class;
                current = current.getSuperclass()) {
            if (NETWORK_EXCEPTION_NAMES.contains(current.getSimpleName())) {
                return true;
            }
        }
        return false;
    }

    private static Map<ErrorType, String> createGenericMessages() {
        EnumMap<ErrorType, String> messages = new EnumMap<>(ErrorType.class);
        messages.put(
                ErrorType.AUTHENTICATION,
                "Authentication failed — check the model's API key / credential.");
        messages.put(
                ErrorType.PERMISSION,
                "Request not allowed — the credential lacks permission for this model or"
                        + " endpoint.");
        messages.put(ErrorType.RATE_LIMIT, "Rate limit or quota exceeded — try again later.");
        messages.put(
                ErrorType.INVALID_REQUEST, "The request to the model was rejected as invalid.");
        messages.put(ErrorType.UPSTREAM, "The upstream model service returned an error.");
        messages.put(
                ErrorType.CONNECTION,
                "Could not reach the model service — network error or timeout.");
        messages.put(ErrorType.INTERNAL, "An unexpected internal error occurred.");
        messages.put(
                ErrorType.SETUP,
                "The session could not be prepared — check the agent's model, tools and knowledge"
                        + " bases.");
        messages.put(ErrorType.UNKNOWN, "The reply failed with an unknown error.");
        return Collections.unmodifiableMap(messages);
    }
}
