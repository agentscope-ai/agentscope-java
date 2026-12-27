/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.agentscope.core.a2a.agent;

import io.agentscope.core.a2a.agent.card.AgentCardResolver;
import io.agentscope.core.a2a.agent.card.FixedAgentCardResolver;
import io.agentscope.core.a2a.agent.event.ClientEventContext;
import io.agentscope.core.a2a.agent.event.ClientEventHandlerRouter;
import io.agentscope.core.a2a.agent.utils.LoggerUtil;
import io.agentscope.core.a2a.agent.utils.MessageConvertUtil;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentEventEmitter;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.interruption.InterruptContext;
import io.agentscope.core.memory.Memory;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.MiddlewareBase.ExtensionPoint;
import io.agentscope.core.middleware.MiddlewareChain;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.http.A2AHttpClientFactory;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfig;
import org.a2aproject.sdk.client.transport.rest.RestTransport;
import org.a2aproject.sdk.client.transport.rest.RestTransportConfig;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.context.ContextView;

/**
 * The implementation of Agent for A2A(Agent2Agent).
 *
 * <p>Agent description should get from AgentCard. If AgentCard get failed, description will be default value from
 * {@link Agent#getDescription()}
 *
 * <p>Every call resolves the AgentCard again. If no card is found for the name of this agent, the call fails with an
 * {@link IllegalStateException} that names the agent and the resolver.
 *
 * <p>Default calls prefer A2A 1.0 and use the compatibility client for 0.3 JSON-RPC
 * endpoints. Explicit transports require a matching 1.0 interface.
 *
 * <p>Example Usage:
 * <pre>{@code
 *  // Simple usage.
 *  AgentCard agentCard = generateAgentCardByCode();
 *  A2aAgent a2aAgent = A2aAgent.builder().name("remote-agent-name").agentCard(agentCard).build();
 *
 *  // Auto get AgentCard
 *  AgentCardResolver agentCardResolver = WellKnownAgentCardResolver.builder().baseUrl("http://127.0.0.1:8080").build();
 *  A2aAgent a2aAgent = A2aAgent.builder().name("remote-agent-name").agentCardResolver(agentCardResolver).build();
 * }</pre>
 */
public class A2aAgent extends AgentBase {

    private static final Logger log = LoggerFactory.getLogger(A2aAgent.class);

    private static final String INTERRUPT_HINT_PATTERN = "Task %s interrupt successfully.";

    /** Reactor context key of the {@link ReplyEvents} of a call. */
    private static final String EVENT_EMITTER_KEY = A2aAgent.class.getName() + ".replyEvents";

    private final AgentCardResolver agentCardResolver;

    private final A2aAgentConfig a2aAgentConfig;

    /** The memory given to the builder, shared by all sessions, or {@code null}. */
    private final Memory memory;

    /** The state of each session, which holds its history unless {@link #memory} is set. */
    private final Map<Session, AgentState> sessions = new ConcurrentHashMap<>();

    private final ClientEventHandlerRouter clientEventHandlerRouter;

    /** Replaces the client built for a call, for tests; {@code null} to keep it. */
    private final UnaryOperator<Client> clientReplacer;

    /** The middlewares active at onAgent, outermost first. */
    private final List<MiddlewareBase> agentMiddlewares;

    /** The middlewares active at onReasoning, outermost first. */
    private final List<MiddlewareBase> reasoningMiddlewares;

    /** The call in progress in each session, which {@link #interrupt(RuntimeContext)} cancels. */
    private final Map<Session, A2aCall> runningCalls = new ConcurrentHashMap<>();

    private A2aAgent(
            String name,
            String description,
            Memory memory,
            List<Hook> hooks,
            AgentCardResolver agentCardResolver,
            A2aAgentConfig a2aAgentConfig,
            UnaryOperator<Client> clientReplacer,
            List<MiddlewareBase> middlewares) {
        super(name, description, hooks);
        this.a2aAgentConfig = a2aAgentConfig;
        this.agentCardResolver = agentCardResolver;
        this.memory = memory;
        this.clientReplacer = clientReplacer;
        List<MiddlewareBase> ordered = new ArrayList<>(middlewares);
        ordered.sort(Comparator.comparingInt(MiddlewareBase::order).reversed());
        this.agentMiddlewares = activeAt(ordered, ExtensionPoint.ON_AGENT);
        this.reasoningMiddlewares = activeAt(ordered, ExtensionPoint.ON_REASONING);
        LoggerUtil.debug(log, "A2aAgent init with config: {}", a2aAgentConfig);
        this.clientEventHandlerRouter = new ClientEventHandlerRouter();
    }

    /**
     * Calls the remote agent and streams the events of the call: {@link AgentStartEvent}, the
     * text and thinking the remote agent streams as {@link TextBlockDeltaEvent}s and {@link
     * ThinkingBlockDeltaEvent}s, {@link AgentResultEvent} with the message {@code call()} returns,
     * and {@link AgentEndEvent}. Tool calls and tool results are only in the result message. A
     * failed call ends the stream with its error.
     *
     * @param msgs the input messages
     * @return the events of the call
     */
    public Flux<AgentEvent> streamEvents(List<Msg> msgs) {
        return streamEvents(msgs, null);
    }

    /**
     * Calls the remote agent and streams the events of the call, see {@link
     * #streamEvents(List)}.
     *
     * @param msg the input message
     * @return the events of the call
     */
    public Flux<AgentEvent> streamEvents(Msg msg) {
        return streamEvents(List.of(msg), null);
    }

    /**
     * Calls the remote agent and streams the events of the call, see {@link
     * #streamEvents(List)}.
     *
     * @param msgs the input messages
     * @param context the context of the call, or {@code null}
     * @return the events of the call
     */
    public Flux<AgentEvent> streamEvents(List<Msg> msgs, RuntimeContext context) {
        return buildAgentStream(msgs, context, this::doCall);
    }

    /** {@code call()} returns the result of the same event stream, so that both agree. */
    @Override
    protected Mono<Msg> callInternal(
            List<Msg> msgs, RuntimeContext context, Function<List<Msg>, Mono<Msg>> doCallFn) {
        return buildAgentStream(msgs, context, doCallFn)
                .ofType(AgentResultEvent.class)
                .map(AgentResultEvent::getResult)
                .takeLast(1)
                .next();
    }

    private static List<MiddlewareBase> activeAt(
            List<MiddlewareBase> middlewares, ExtensionPoint point) {
        return middlewares.stream()
                .filter(each -> null == each.activePoints() || each.activePoints().contains(point))
                .toList();
    }

    private Flux<AgentEvent> buildAgentStream(
            List<Msg> msgs, RuntimeContext context, Function<List<Msg>, Mono<Msg>> doCallFn) {
        return MiddlewareChain.build(
                        agentMiddlewares,
                        this,
                        null == context ? RuntimeContext.empty() : context,
                        MiddlewareBase::onAgent,
                        input -> runAgent(input.msgs(), context, doCallFn))
                .apply(new AgentInput(null == msgs ? List.of() : msgs));
    }

    private Flux<AgentEvent> runAgent(
            List<Msg> msgs, RuntimeContext context, Function<List<Msg>, Mono<Msg>> doCallFn) {
        String replyId = UUID.randomUUID().toString().replace("-", "");
        return Flux.create(
                sink -> {
                    sink.next(
                            new AgentStartEvent(
                                    null == context ? null : context.getSessionId(),
                                    replyId,
                                    getName()));
                    Mono<Msg> lifecycle = runLifecycle(msgs, doCallFn);
                    if (null != context) {
                        lifecycle =
                                lifecycle.contextWrite(c -> c.put(RUNTIME_CONTEXT_KEY, context));
                    }
                    Disposable disposable =
                            lifecycle
                                    .contextWrite(
                                            c ->
                                                    c.put(
                                                            EVENT_EMITTER_KEY,
                                                            new ReplyEvents(replyId, sink::next)))
                                    .doFinally(
                                            signal -> {
                                                sink.next(new AgentEndEvent(replyId));
                                                sink.complete();
                                            })
                                    .contextWrite(sink.contextView())
                                    .subscribe(
                                            result -> sink.next(new AgentResultEvent(result)),
                                            sink::error);
                    sink.onCancel(disposable);
                },
                FluxSink.OverflowStrategy.BUFFER);
    }

    /**
     * Calls the remote agent in the session of {@code context}. Each session, set by the user and
     * session id of the context, has its own history, and its calls run one at a time. Without a
     * session id, calls use the session named after the agent.
     *
     * @param msgs the input messages
     * @param context the context of the call, or {@code null}
     * @return the reply of the remote agent
     */
    public Mono<Msg> call(List<Msg> msgs, RuntimeContext context) {
        return callInternal(msgs, context, this::doCall);
    }

    /**
     * Returns the state of the session of {@code context}, which holds its history unless a
     * memory was given to the builder.
     *
     * @param context the context of the session, or {@code null} for the default session
     * @return the state of the session
     */
    public AgentState getAgentState(RuntimeContext context) {
        return stateOf(sessionOf(context));
    }

    /**
     * Returns the state of the default session.
     *
     * @deprecated use {@link #getAgentState(RuntimeContext)}.
     */
    @Deprecated
    @Override
    public AgentState getAgentState() {
        return getAgentState(null);
    }

    /**
     * Cancels the remote task of the call in progress in the session of {@code context}, if any.
     *
     * @param context the context of the session, or {@code null} for the default session
     */
    public void interrupt(RuntimeContext context) {
        cancelRemoteTask(sessionOf(context)).block();
    }

    /** Calls of the same session run one at a time, since they share its history. */
    @Override
    protected Object callSerializationKey(RuntimeContext rc) {
        return sessionOf(rc);
    }

    @Override
    protected Mono<Msg> doCall(List<Msg> msgs) {
        return Mono.deferContextual(
                view -> {
                    Session session = sessionOf(view.getOrDefault(RUNTIME_CONTEXT_KEY, null));
                    if (msgs != null && !msgs.isEmpty()) {
                        addToHistory(session, msgs);
                    }
                    // The client is closed however the call ends, also when it is cancelled.
                    Mono<Msg> request =
                            Mono.using(
                                            () -> startCall(session),
                                            call -> execute(call, session, view),
                                            this::endCall)
                                    .doOnNext(reply -> addToHistory(session, List.of(reply)));
                    // Card discovery and non-streaming SDK calls perform blocking HTTP.
                    return Schedulers.isInNonBlockingThread()
                            ? request.subscribeOn(Schedulers.boundedElastic())
                            : request;
                });
    }

    /** The user and session id of {@code context}; by default the session named after the agent. */
    private Session sessionOf(RuntimeContext context) {
        String sessionId = null == context ? null : context.getSessionId();
        return new Session(
                null == context ? null : context.getUserId(),
                null == sessionId || sessionId.isBlank() ? getName() : sessionId);
    }

    private AgentState stateOf(Session session) {
        return sessions.computeIfAbsent(
                session,
                each ->
                        AgentState.builder()
                                .userId(each.userId())
                                .sessionId(each.sessionId())
                                .build());
    }

    private List<Msg> historyOf(Session session) {
        return null != memory ? memory.getMessages() : stateOf(session).getContext();
    }

    private void addToHistory(Session session, List<Msg> msgs) {
        if (null != memory) {
            msgs.forEach(memory::addMessage);
        } else {
            stateOf(session).contextMutable().addAll(msgs);
        }
    }

    private A2aCall startCall(Session session) {
        String requestId = UUID.randomUUID().toString();
        AgentCard agentCard = agentCardResolver.getAgentCard(getName());
        if (null == agentCard) {
            throw new IllegalStateException(
                    "No AgentCard found for A2A agent '"
                            + getName()
                            + "' via "
                            + agentCardResolver.getClass().getSimpleName()
                            + ". Check that the agent name matches the name registered on the"
                            + " server.");
        }
        StreamTrackingHttpClient httpClient =
                this.a2aAgentConfig.clientTransports().isEmpty()
                        ? new StreamTrackingHttpClient(A2AHttpClientFactory.create())
                        : null;
        A2aCallClient client = buildA2aClient(agentCard, httpClient);
        LoggerUtil.debug(
                log, "[{}] A2aAgent build A2a Client with Agent Card: {}.", requestId, agentCard);
        A2aCall call =
                new A2aCall(
                        requestId,
                        session,
                        client,
                        httpClient,
                        new ClientEventContext(requestId, this),
                        isStreaming(agentCard),
                        new AtomicBoolean(),
                        new AtomicBoolean());
        runningCalls.put(session, call);
        return call;
    }

    private Mono<Msg> execute(A2aCall call, Session session, ContextView view) {
        List<Msg> history = historyOf(session);
        LoggerUtil.info(log, "[{}] A2aAgent start call.", call.requestId());
        LoggerUtil.debug(log, "[{}] A2aAgent call with input messages: ", call.requestId());
        LoggerUtil.logTextMsgDetail(log, history);
        call.eventContext().setHooks(getSortedHooks());
        call.eventContext().setInputMessages(history);
        ReplyEvents events = view.getOrDefault(EVENT_EMITTER_KEY, null);
        RuntimeContext context = view.getOrDefault(RUNTIME_CONTEXT_KEY, RuntimeContext.empty());
        AtomicReference<Msg> reply = new AtomicReference<>();
        Function<ReasoningInput, Flux<AgentEvent>> exchange =
                input -> exchange(call, input.messages(), events, reply);
        return Mono.defer(
                        () ->
                                checkInterruptedAsync()
                                        .thenMany(
                                                MiddlewareChain.build(
                                                                reasoningMiddlewares,
                                                                this,
                                                                context,
                                                                MiddlewareBase::onReasoning,
                                                                exchange)
                                                        .apply(
                                                                new ReasoningInput(
                                                                        history,
                                                                        List.of(),
                                                                        GenerateOptions.builder()
                                                                                .build())))
                                        .doOnNext(
                                                event -> {
                                                    if (null != events) {
                                                        events.emitter().emit(event);
                                                    }
                                                })
                                        .then(Mono.fromSupplier(reply::get)))
                .doOnError(
                        e ->
                                LoggerUtil.error(
                                        log, "[{}] A2aAgent execute error.", call.requestId(), e));
    }

    /**
     * Sends {@code msgs} to the remote agent, carrying the user and session id of the call: the
     * user id as an envelope-level metadata key and the session id as the A2A {@code contextId}.
     * Streams the text and thinking it replies with, and keeps its reply in {@code reply}.
     */
    private Flux<AgentEvent> exchange(
            A2aCall call, List<Msg> msgs, ReplyEvents events, AtomicReference<Msg> reply) {
        return Flux.create(
                sink -> {
                    call.eventContext()
                            .setEventEmitter(
                                    null == events ? call.requestId() : events.replyId(),
                                    sink::next);
                    Disposable disposable =
                            doExecute(
                                            call,
                                            MessageConvertUtil.convertFromMsg(
                                                    msgs,
                                                    call.session().userId(),
                                                    call.session().sessionId()))
                                    .subscribe(
                                            msg -> {
                                                reply.set(msg);
                                                sink.complete();
                                            },
                                            sink::error);
                    sink.onCancel(disposable);
                },
                FluxSink.OverflowStrategy.BUFFER);
    }

    private void endCall(A2aCall call) {
        runningCalls.remove(call.session(), call);
        // The default transports do not close their streams, so a cancelled call would keep
        // receiving the events of the remote task.
        if (null != call.httpClient()) {
            call.httpClient().cancelStreams();
        }
        Task task = call.eventContext().getTask();
        if (call.cancelled().get()
                && null != task
                && call.cancelSent().compareAndSet(false, true)) {
            // Nobody waits for the reply anymore, so stop the remote work too. Off the cancelling
            // thread, as the request blocks; the client is closed once it is done.
            Schedulers.boundedElastic().schedule(() -> cancelAndClose(call, task.id()));
            return;
        }
        closeClient(call);
    }

    private void cancelAndClose(A2aCall call, String taskId) {
        try {
            call.client().cancelTask(taskId);
            LoggerUtil.debug(
                    log,
                    "[{}] A2aAgent cancelled task {} of a cancelled call.",
                    call.requestId(),
                    taskId);
        } catch (RuntimeException e) {
            LoggerUtil.warn(
                    log,
                    "[{}] A2aAgent failed to cancel task {} of a cancelled call: {}",
                    call.requestId(),
                    taskId,
                    e.getMessage());
        } finally {
            closeClient(call);
        }
    }

    private void closeClient(A2aCall call) {
        call.client().close();
        LoggerUtil.debug(log, "[{}] A2aAgent close A2a Client.", call.requestId());
    }

    /** Cancels the remote task of the call in progress in the default session, if any. */
    @Override
    public void interrupt() {
        super.interrupt();
        interrupt((RuntimeContext) null);
    }

    /** Cancels the remote task of the call in progress in the default session, if any. */
    @Override
    public void interrupt(Msg msg) {
        super.interrupt(msg);
        interrupt((RuntimeContext) null);
    }

    @Override
    protected Mono<Void> doObserve(Msg msg) {
        return Mono.deferContextual(
                view -> {
                    addToHistory(
                            sessionOf(view.getOrDefault(RUNTIME_CONTEXT_KEY, null)), List.of(msg));
                    return Mono.empty();
                });
    }

    @Override
    protected Mono<Msg> handleInterrupt(InterruptContext context, Msg... originalArgs) {
        return Mono.deferContextual(
                view -> cancelRemoteTask(sessionOf(view.getOrDefault(RUNTIME_CONTEXT_KEY, null))));
    }

    /** Cancels the remote task of the call in progress in {@code session}, if it has one yet. */
    private Mono<Msg> cancelRemoteTask(Session session) {
        A2aCall call = runningCalls.get(session);
        Task task = null == call ? null : call.eventContext().getTask();
        if (null == task || !call.cancelSent().compareAndSet(false, true)) {
            return Mono.empty();
        }
        LoggerUtil.debug(log, "[{}] A2aAgent handle interrupt.", call.requestId());
        try {
            String taskId = task.id();
            call.client().cancelTask(taskId);
            return Mono.just(
                    Msg.builder()
                            .content(
                                    TextBlock.builder()
                                            .text(String.format(INTERRUPT_HINT_PATTERN, taskId))
                                            .build())
                            .build());
        } catch (A2AClientException e) {
            call.cancelSent().set(false);
            return Mono.just(
                    Msg.builder()
                            .content(TextBlock.builder().text(e.getMessage()).build())
                            .build());
        }
    }

    /**
     * Create a new {@link Builder} instance for {@link A2aAgent}.
     *
     * @return new builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns the memory given to the builder, or else the history of the default session.
     *
     * @return the memory
     * @deprecated use {@link #getAgentState(RuntimeContext)}.
     */
    @Deprecated
    public Memory getMemory() {
        return null != memory ? memory : new StateMemory(getAgentState(null));
    }

    /** Whether the client streams, decided the same way as {@link Client#sendMessage}. */
    private boolean isStreaming(AgentCard agentCard) {
        ClientConfig clientConfig = this.a2aAgentConfig.clientConfig();
        return (null == clientConfig || clientConfig.isStreaming())
                && null != agentCard.capabilities()
                && agentCard.capabilities().streaming();
    }

    /**
     * Builds the client of a call. Explicit transports replace both defaults and supply their
     * own HTTP clients. By default the SDK uses card order, or registration order when the
     * caller sets useClientPreference.
     */
    private A2aCallClient buildA2aClient(AgentCard agentCard, StreamTrackingHttpClient httpClient) {
        // The 1.0 SDK selects the first interface for each binding, regardless of version.
        // Filter before building the client so a mixed card never sends 1.0 to a 0.3 URL.
        List<AgentInterface> current =
                agentCard.supportedInterfaces().stream()
                        .filter(endpoint -> endpoint.protocolVersion().matches("1\\.0(\\.[0-9]+)?"))
                        .filter(endpoint -> !endpoint.url().isBlank())
                        .toList();
        String rpc = TransportProtocol.JSONRPC.asString();
        String rest = TransportProtocol.HTTP_JSON.asString();
        if (httpClient != null
                && current.stream()
                        .map(AgentInterface::protocolBinding)
                        .noneMatch(binding -> rpc.equals(binding) || rest.equals(binding))) {
            return LegacyCallClient.create(agentCard, a2aAgentConfig.clientConfig(), httpClient);
        }
        if (current.isEmpty()) {
            throw new A2AClientException(
                    "Custom A2A transports require a compatible 1.0 interface in the AgentCard.");
        }
        AgentCard selected =
                current.size() == agentCard.supportedInterfaces().size()
                        ? agentCard
                        : AgentCard.builder(agentCard).supportedInterfaces(current).build();
        ClientBuilder builder = Client.builder(selected);
        if (null != httpClient) {
            builder.withTransport(JSONRPCTransport.class, new JSONRPCTransportConfig(httpClient));
            builder.withTransport(RestTransport.class, new RestTransportConfig(httpClient));
        } else {
            this.a2aAgentConfig.clientTransports().forEach(builder::withTransport);
        }
        builder.clientConfig(this.a2aAgentConfig.clientConfig());
        Client client = builder.build();
        return new A2aCallClient.Current(
                null == clientReplacer ? client : clientReplacer.apply(client));
    }

    private Mono<Msg> doExecute(A2aCall call, Message message) {
        return Mono.create(
                sink -> {
                    String requestId = call.requestId();
                    ClientEventContext eventContext = call.eventContext();
                    A2aCallClient client = call.client();
                    eventContext.setSink(sink);
                    sink.onCancel(() -> call.cancelled().set(true));
                    Consumer<ClientEvent> a2aEventConsumer =
                            event -> {
                                if (call.cancelled().get()) {
                                    // Events still in flight when the call was cancelled.
                                    return;
                                }
                                LoggerUtil.trace(
                                        log,
                                        "[{}] A2aAgent receive event {}: ",
                                        requestId,
                                        event.getClass().getSimpleName());
                                LoggerUtil.logA2aClientEventDetail(log, event);
                                clientEventHandlerRouter.handle(event, eventContext);
                            };
                    client.sendMessage(
                            message,
                            a2aEventConsumer,
                            err -> {
                                if (err == null) {
                                    if (eventContext.isTerminalDelivered()) {
                                        return;
                                    }
                                    LoggerUtil.warn(
                                            log,
                                            "[{}] A2aAgent stream completed before final response.",
                                            requestId);
                                    eventContext.completeExceptionally(
                                            new IllegalStateException(
                                                    "A2A stream completed before final response."));
                                    return;
                                }
                                if (err instanceof CancellationException) {
                                    LoggerUtil.warn(
                                            log, "[{}] A2aAgent sendMessage cancelled.", requestId);
                                    eventContext.completeExceptionally(err);
                                    return;
                                }
                                eventContext.completeExceptionally(err);
                            });
                    if (!call.streaming() && !eventContext.isTerminalDelivered()) {
                        // A non-streaming reply is the only event, so an unfinished task ends here.
                        eventContext.completeExceptionally(
                                new IllegalStateException(unfinishedTaskMessage(eventContext)));
                    }
                });
    }

    private static String unfinishedTaskMessage(ClientEventContext eventContext) {
        Task task = eventContext.getTask();
        if (null == task) {
            return "A2A reply ended without a final response.";
        }
        return "A2A task "
                + task.id()
                + " is still in state "
                + (null != task.status() ? task.status().state() : null)
                + " after a non-streaming reply; A2aAgent does not poll unfinished tasks.";
    }

    /** Where the events of a reply go. */
    private record ReplyEvents(String replyId, AgentEventEmitter emitter) {}

    /** The client and the event context of one call. */
    private record A2aCall(
            String requestId,
            Session session,
            A2aCallClient client,
            StreamTrackingHttpClient httpClient,
            ClientEventContext eventContext,
            boolean streaming,
            AtomicBoolean cancelled,
            AtomicBoolean cancelSent) {}

    /** A session of the agent. */
    private record Session(String userId, String sessionId) {}

    /** The history of a session, seen as a {@link Memory}. */
    private record StateMemory(AgentState state) implements Memory {

        @Override
        public void saveTo(AgentStateStore stateStore, String userId, String sessionId) {
            throw new UnsupportedOperationException("Save the AgentState of the session instead");
        }

        @Override
        public void loadFrom(AgentStateStore stateStore, String userId, String sessionId) {
            throw new UnsupportedOperationException("Load the AgentState of the session instead");
        }

        @Override
        public void addMessage(Msg message) {
            state.contextMutable().add(message);
        }

        @Override
        public List<Msg> getMessages() {
            return state.getContext();
        }

        @Override
        public void deleteMessage(int index) {
            state.contextMutable().remove(index);
        }

        @Override
        public void clear() {
            state.contextMutable().clear();
        }
    }

    public static class Builder {

        private String name;

        private AgentCardResolver agentCardResolver;

        private A2aAgentConfig a2aAgentConfig;

        private Memory memory;

        private final List<Hook> hooks = new ArrayList<>();

        private final List<MiddlewareBase> middlewares = new ArrayList<>();

        private UnaryOperator<Client> clientReplacer;

        /**
         * Set the name of the A2aAgent.
         *
         * @param name the name to set
         * @return the current Builder instance for method chaining
         */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        /**
         * Set the {@link AgentCard} for the A2aAgent.
         *
         * <p>It will be auto-generated to {@link FixedAgentCardResolver}.
         *
         * @param agentCard the AgentCard to set
         * @return the current Builder instance for method chaining
         * @see #agentCardResolver(AgentCardResolver)
         */
        public Builder agentCard(AgentCard agentCard) {
            return agentCardResolver(FixedAgentCardResolver.builder().agentCard(agentCard).build());
        }

        /**
         * Set the {@link AgentCardResolver} for the A2aAgent.
         *
         * <p>When both {@link #agentCard(AgentCard)} and this method are called on the same builder, the later call
         * will override the earlier one.
         *
         * @param agentCardResolver the AgentCardResolver to set, null value will be ignored.
         * @return the current Builder instance for method chaining
         */
        public Builder agentCardResolver(AgentCardResolver agentCardResolver) {
            if (null == agentCardResolver) {
                return this;
            }
            if (null != this.agentCardResolver) {
                LoggerUtil.warn(
                        log,
                        "agentCardResolver {} will be replaced by {}",
                        this.agentCardResolver.getClass().getSimpleName(),
                        agentCardResolver.getClass().getSimpleName());
            }
            this.agentCardResolver = agentCardResolver;
            return this;
        }

        /**
         * Set the {@link A2aAgentConfig} for the A2aAgent.
         *
         * @param a2aAgentConfig the A2aAgentConfig to set
         * @return the current Builder instance for method chaining
         */
        public Builder a2aAgentConfig(A2aAgentConfig a2aAgentConfig) {
            this.a2aAgentConfig = a2aAgentConfig;
            return this;
        }

        /**
         * Set a {@link Memory} shared by all the sessions of the A2aAgent. Without it, each
         * session keeps its history in its {@link AgentState}.
         *
         * @param memory the Memory to set
         * @return the current Builder instance for method chaining
         * @deprecated use the {@link AgentState} of each session, see {@link
         *     A2aAgent#getAgentState(RuntimeContext)}.
         */
        @Deprecated
        public Builder memory(Memory memory) {
            this.memory = memory;
            return this;
        }

        /**
         * Has no effect, see {@link AgentBase#AgentBase(String, String, boolean, List)}.
         *
         * @param checkRunning ignored
         * @return the current Builder instance for method chaining
         * @deprecated since 2.0.0, has no effect.
         */
        @Deprecated(since = "2.0.0")
        public Builder checkRunning(boolean checkRunning) {
            return this;
        }

        /**
         * Add a {@link Hook} to the A2aAgent.
         *
         * @param hook the Hook to add
         * @return the current Builder instance for method chaining
         */
        public Builder hook(Hook hook) {
            this.hooks.add(hook);
            return this;
        }

        /**
         * Add multiple {@link Hook}s to the A2aAgent.
         *
         * @param hooks the list of Hooks to add
         * @return the current Builder instance for method chaining
         */
        public Builder hooks(List<Hook> hooks) {
            this.hooks.addAll(hooks);
            return this;
        }

        /**
         * Add a {@link MiddlewareBase} to the A2aAgent. {@code onAgent} wraps the whole call and
         * {@code onReasoning} wraps the exchange with the remote agent: its input messages are
         * the messages sent, and its events are the text and thinking the remote agent streams.
         * The other extension points do not apply to a remote agent.
         *
         * @param middleware the middleware to add
         * @return the current Builder instance for method chaining
         */
        public Builder middleware(MiddlewareBase middleware) {
            this.middlewares.add(middleware);
            return this;
        }

        /**
         * Add multiple {@link MiddlewareBase}s to the A2aAgent, see {@link
         * #middleware(MiddlewareBase)}.
         *
         * @param middlewares the middlewares to add
         * @return the current Builder instance for method chaining
         */
        public Builder middlewares(List<? extends MiddlewareBase> middlewares) {
            this.middlewares.addAll(middlewares);
            return this;
        }

        /** Replaces the client built for a call, for tests. */
        Builder clientReplacer(UnaryOperator<Client> clientReplacer) {
            this.clientReplacer = clientReplacer;
            return this;
        }

        /**
         * Build the A2aAgent instance.
         *
         * @return the built A2aAgent instance
         * @throws IllegalArgumentException if agentCardResolver is not set
         */
        public A2aAgent build() {
            if (null == this.agentCardResolver) {
                throw new IllegalArgumentException("agentCardResolver is required");
            }
            if (null == this.a2aAgentConfig) {
                this.a2aAgentConfig = A2aAgentConfig.builder().build();
            }
            return new A2aAgent(
                    this.name,
                    getDescriptionFromAgentCard(),
                    this.memory,
                    this.hooks,
                    this.agentCardResolver,
                    this.a2aAgentConfig,
                    this.clientReplacer,
                    this.middlewares);
        }

        private String getDescriptionFromAgentCard() {
            try {
                AgentCard agentCard = this.agentCardResolver.getAgentCard(this.name);
                return null != agentCard ? agentCard.description() : null;
            } catch (Exception ignored) {
                return null;
            }
        }
    }
}
