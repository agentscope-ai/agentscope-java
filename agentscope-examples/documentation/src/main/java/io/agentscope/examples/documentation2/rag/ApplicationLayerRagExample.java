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
package io.agentscope.examples.documentation2.rag;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.Toolkit;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import reactor.core.publisher.Flux;

/**
 * ApplicationLayerRagExample - A minimal v2 retrieval-augmented generation pattern.
 *
 * <p>AgentScope v2 keeps retrieval in the application layer. This example makes the three steps
 * explicit:
 *
 * <ol>
 *   <li>Emit a {@link RetrievalResult} with the documents and their scores.
 *   <li>Build an application-owned prompt from the same matches.
 *   <li>Forward each event from a normal {@link ReActAgent} in an {@link AgentUpdate}.
 * </ol>
 *
 * <p>The in-memory keyword retriever keeps this example runnable without a vector database or an
 * embedding service. In a production application, replace {@link KeywordRetriever#retrieve(String,
 * int)} with a call to the application's embedding model and vector store; the prompt construction
 * and agent invocation remain the same.
 *
 * <p><b>Run:</b>
 *
 * <pre>
 *   export DASHSCOPE_API_KEY=your_key
 *   mvn exec:java -pl agentscope-examples/documentation \
 *       -Dexec.mainClass=io.agentscope.examples.documentation2.rag.ApplicationLayerRagExample
 * </pre>
 */
public class ApplicationLayerRagExample {

    private static final List<KnowledgeDocument> DOCUMENTS =
            List.of(
                    new KnowledgeDocument(
                            "refund-policy",
                            "refunds-1",
                            "Refunds are available within 30 days of purchase. "
                                    + "Annual subscriptions are refunded prorated.",
                            Map.of("source", "Billing FAQ")),
                    new KnowledgeDocument(
                            "support-hours",
                            "hours-1",
                            "Customer support is available Monday through Friday, "
                                    + "09:00 to 18:00 China Standard Time.",
                            Map.of("source", "Support FAQ")),
                    new KnowledgeDocument(
                            "security",
                            "security-1",
                            "Production data is encrypted in transit and at rest. "
                                    + "Support staff never request account passwords.",
                            Map.of("source", "Security FAQ")));

    public static void main(String[] args) {
        requireDashScopeApiKey();

        String question = "I bought an annual subscription 10 days ago. Can I receive a refund?";
        System.out.println("Question: " + question);

        ReActAgent agent =
                ReActAgent.builder()
                        .name("SupportAssistant")
                        .sysPrompt(
                                "You are a customer-support assistant. Answer only with the "
                                        + "retrieved context. If it does not contain the answer, "
                                        + "say that you do not know.")
                        .model("dashscope:qwen-plus")
                        .toolkit(new Toolkit())
                        .build();

        stream(question, agent::streamEvents)
                .doOnNext(
                        event -> {
                            if (event instanceof RetrievalResult result) {
                                for (Match match : result.matches()) {
                                    KnowledgeDocument doc = match.document();
                                    System.out.printf(
                                            "Source: %s (%s, score=%d)%n",
                                            doc.docId(), doc.chunkId(), match.score());
                                }
                                System.out.println("\nAnswer: ");
                            } else if (event instanceof AgentUpdate update
                                    && update.event() instanceof TextBlockDeltaEvent textDelta) {
                                System.out.print(textDelta.getDelta());
                            }
                        })
                .blockLast();
        System.out.println();
    }

    sealed interface RagEvent {}

    record RetrievalResult(List<Match> matches) implements RagEvent {}

    record AgentUpdate(AgentEvent event) implements RagEvent {}

    static Flux<RagEvent> stream(
            String question, Function<UserMessage, Flux<AgentEvent>> streamEvents) {
        KeywordRetriever retriever = new KeywordRetriever(DOCUMENTS);
        return Flux.defer(
                () -> {
                    List<Match> matches = retriever.retrieve(question, 2);
                    UserMessage prompt = new UserMessage(buildRagPrompt(question, matches));
                    return Flux.<RagEvent>just(new RetrievalResult(matches))
                            .concatWith(
                                    Flux.defer(() -> streamEvents.apply(prompt))
                                            .map(AgentUpdate::new));
                });
    }

    private static void requireDashScopeApiKey() {
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException(
                    "DASHSCOPE_API_KEY is required. Set it before running this example.");
        }
    }

    private static String buildRagPrompt(String question, List<Match> matches) {
        String context =
                matches.isEmpty()
                        ? "(No relevant documents were retrieved.)"
                        : matches.stream()
                                .map(Match::document)
                                .map(
                                        document ->
                                                "[" + document.docId() + "]\n" + document.content())
                                .collect(Collectors.joining("\n\n"));
        return """
        Retrieved context:
        %s

        User question:
        %s
        """
                .formatted(context, question);
    }

    record KnowledgeDocument(
            String docId, String chunkId, String content, Map<String, String> metadata) {}

    record Match(KnowledgeDocument document, int score) {}

    /** A deliberately small application-owned retriever for this self-contained example. */
    private static final class KeywordRetriever {

        private static final Pattern TOKEN_SPLITTER = Pattern.compile("[^a-z0-9]+");

        private final List<KnowledgeDocument> documents;

        private KeywordRetriever(List<KnowledgeDocument> documents) {
            this.documents = List.copyOf(documents);
        }

        private List<Match> retrieve(String query, int limit) {
            Set<String> queryTerms = terms(query);
            return documents.stream()
                    .map(document -> new Match(document, score(queryTerms, document.content())))
                    .filter(match -> match.score() > 0)
                    .sorted(
                            Comparator.comparingInt(Match::score)
                                    .reversed()
                                    .thenComparing(match -> match.document().docId()))
                    .limit(limit)
                    .toList();
        }

        private static int score(Set<String> queryTerms, String document) {
            Set<String> documentTerms = terms(document);
            return (int) queryTerms.stream().filter(documentTerms::contains).count();
        }

        private static Set<String> terms(String text) {
            return TOKEN_SPLITTER
                    .splitAsStream(text.toLowerCase(Locale.ROOT))
                    .filter(term -> term.length() > 2)
                    .collect(Collectors.toUnmodifiableSet());
        }
    }
}
