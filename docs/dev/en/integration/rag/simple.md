---
title: Simple
zh_link: /dev/zh/integration/rag/simple
---

`agentscope-extensions-rag-simple` is the "DIY end-to-end" RAG implementation: it bundles document readers, chunking strategies, embedding adapters, and five out-of-the-box vector store adapters.

Use it when: you're happy to run embeddings + vector store yourself and don't want a third-party RAG platform.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-rag-simple</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## Quickstart

```java
import io.agentscope.core.embedding.dashscope.DashScopeTextEmbedding;
import io.agentscope.core.rag.knowledge.SimpleKnowledge;
import io.agentscope.core.rag.store.InMemoryStore;
import io.agentscope.core.rag.model.RetrieveConfig;

// 1) Embedding model
EmbeddingModel embeddings = DashScopeTextEmbedding.builder()
    .apiKey(System.getenv("DASHSCOPE_API_KEY"))
    .modelName("text-embedding-v3")
    .dimensions(1024)
    .build();

// 2) Vector store (in-process here)
VDBStoreBase store = InMemoryStore.builder().dimensions(1024).build();

// 3) Assemble Knowledge
SimpleKnowledge knowledge = SimpleKnowledge.builder()
    .embeddingModel(embeddings)
    .embeddingStore(store)
    .build();

// 4) Ingest documents
List<Document> docs = new TikaReader().read(input).block();
knowledge.addDocuments(docs).block();

// 5) Retrieve
List<Document> hits = knowledge.retrieve(
    "What is AgentScope?",
    RetrieveConfig.builder().limit(5).scoreThreshold(0.5).build()
).block();
```

## Built-in document readers

The `io.agentscope.core.rag.reader` package contains readers for common formats; each produces `List<Document>`:

| Reader | Input |
| --- | --- |
| `TextReader` | Plain text |
| `PDFReader` | PDF (PDFBox-backed) |
| `WordReader` | Microsoft Word documents |
| `ImageReader` | Images, paired with multimodal embeddings |
| `TikaReader` | Generic Apache Tika fallback |
| `ExternalApiReader` | External parser APIs (OCR / custom pipelines) |

The resulting `Document` objects already carry metadata; pair with `TextChunker` and `SplitStrategy` for chunking.

## Built-in embedding providers

| Class | Service | Mode |
| --- | --- | --- |
| `DashScopeTextEmbedding` | Alibaba Cloud DashScope | Text |
| `DashScopeMultiModalEmbedding` | Alibaba Cloud DashScope | Multimodal (text/image) |
| `OpenAITextEmbedding` | OpenAI-compatible API | Text |
| `OllamaTextEmbedding` | Local Ollama | Text |
| `GeminiEmbeddingModel` | Google Gemini (Developer API / Vertex AI) | Text (`gemini-embedding-001`) & Multimodal (`gemini-embedding-2`) |

`GeminiEmbeddingModel` uses `com.google.genai:google-genai` as an optional dependency—add it to your project when using Gemini embeddings.

Implement `EmbeddingModel` to add your own.

## Cache embeddings on disk

Caching is off by default. To reuse vectors across runs, replace step 3 of the quickstart with the following code. The cache keeps at most 10,000 files and 256 MiB. It evicts least recently used entries first and skips a vector larger than the size limit. Pass `null` for either limit to leave it unbounded.

Limits apply when you store a vector. A file count of zero clears cached vectors on the next write. A size of zero rejects new writes but still enforces the file count limit. You can read any entries that remain.

```java
import io.agentscope.core.embedding.CachingEmbeddingModel;
import io.agentscope.core.embedding.FileEmbeddingCache;
import java.nio.file.Path;
import java.util.Map;

var cache = new FileEmbeddingCache(Path.of(".embedding-cache"), 10_000, 256);
var cached = new CachingEmbeddingModel(embeddings, cache, Map.of());

SimpleKnowledge knowledge = SimpleKnowledge.builder()
    .embeddingModel(cached)
    .embeddingStore(store)
    .usageListener(usage -> System.out.println(
        "cacheHit=" + usage.isCacheHit() + ", tokens=" + usage.getTotalTokens()))
    .build();
```

The key includes the model implementation, name, dimensions, exact text or inline Base64 content, and the configuration map. The built-in OpenAI, Ollama, DashScope and Gemini models also include an endpoint fingerprint. Two servers hosting different weights under the same model name therefore use separate cache entries. URL references and other unsupported inputs go directly to the model.

For models that accept `AudioBlock` or `VideoBlock`, the cache key includes the block type, MIME type and Base64 data. Video keys also include `fps`, `maxFrames`, `minPixels`, `maxPixels` and `totalPixels`. The wrapped model still determines which media it can embed.

Gemini also separates entries by API version, Vertex AI mode, project, location, and the request options `taskType`, `title`, `autoTruncate`, `documentOcr`, and `audioTrackExtraction`. Rotating the API key alone keeps entries reusable. If you override the SDK’s global base URLs, set `baseUrl` on the model explicitly or supply a deployment identifier.

For deployments that share an endpoint, pass a stable identifier such as `Map.of("deployment", "search-v2")`. Include any other settings that affect the vector, such as a model revision. Keep credentials out of the map. Custom models can supply their own parameters through `EmbeddingCacheIdentity` or rely on the caller's map. The two sets of parameters are kept separate.

When the model reports a positive dimension, the cache ignores stored vectors of any other length. If the provider returns a vector of the wrong length, the caller receives the original response and the cache skips the write.

On a hit, `EmbeddingResponse.isCacheHit()` and `EmbeddingUsage.isCacheHit()` return `true`. The listener receives zero input tokens, total tokens and provider time. On a miss, the original usage passes through. If the provider omits usage, the listener is skipped for that call. If a cache write or eviction fails due to an I/O error, the caller still receives the original response without another provider request.

Use `cache.clear()` to remove the cached vectors. Subscribe to the returned Mono to run the operation. The caller remains responsible for closing the underlying model if it is closeable.

## Built-in vector stores

| Implementation | Deployment |
| --- | --- |
| `InMemoryStore` | In-process (dev / testing) |
| `PgVectorStore` | PostgreSQL + pgvector |
| `MilvusStore` | Milvus |
| `QdrantStore` | Qdrant |
| `ElasticsearchStore` | Elasticsearch (`dense_vector`) |

Switching stores is a one-line change: pass a different `VDBStoreBase` to `SimpleKnowledge.builder().embeddingStore(...)`.

## Retrieval parameters

`RetrieveConfig` controls retrieval:

| Field | Notes |
| --- | --- |
| `limit` | Top-K |
| `scoreThreshold` | Minimum score (0–1) |
| `metadata` | Filter by document metadata |

## Wire into an Agent

```java
ReActAgent agent = ReActAgent.builder()
    .name("Assistant")
    .model(model)
    .knowledge(knowledge)
    .ragMode(RAGMode.AGENTIC)   // Agent decides when to retrieve
    .build();
```
