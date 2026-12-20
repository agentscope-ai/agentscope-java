---
title: Simple
en_link: /dev/en/integration/rag/simple
---

`agentscope-extensions-rag-simple` 提供一个"自己掌控全部链路"的 RAG 实现：自带文档读取器、分块策略、Embedding 模型适配、以及 5 个开箱即用的向量库适配器。

适合：你愿意自己跑 embedding + 向量库，不想接入第三方 RAG 平台。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-rag-simple</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## 快速上手

```java
import io.agentscope.core.embedding.dashscope.DashScopeTextEmbedding;
import io.agentscope.core.rag.knowledge.SimpleKnowledge;
import io.agentscope.core.rag.store.InMemoryStore;
import io.agentscope.core.rag.model.RetrieveConfig;

// 1) Embedding 模型
EmbeddingModel embeddings = DashScopeTextEmbedding.builder()
    .apiKey(System.getenv("DASHSCOPE_API_KEY"))
    .modelName("text-embedding-v3")
    .dimensions(1024)
    .build();

// 2) 向量库（这里用进程内的实现）
VDBStoreBase store = InMemoryStore.builder().dimensions(1024).build();

// 3) 组装 Knowledge
SimpleKnowledge knowledge = SimpleKnowledge.builder()
    .embeddingModel(embeddings)
    .embeddingStore(store)
    .build();

// 4) 写入文档
List<Document> docs = new TikaReader().read(input).block();
knowledge.addDocuments(docs).block();

// 5) 检索
List<Document> hits = knowledge.retrieve(
    "什么是 AgentScope？",
    RetrieveConfig.builder().limit(5).scoreThreshold(0.5).build()
).block();
```

## 内置文档读取器

`io.agentscope.core.rag.reader` 包提供了一组常见格式的 Reader，全部产出 `List<Document>`：

| Reader | 输入 |
| --- | --- |
| `TextReader` | 纯文本 |
| `PDFReader` | PDF（基于 PDFBox） |
| `WordReader` | Word 文档 |
| `ImageReader` | 图片，配合多模态 embedding 使用 |
| `TikaReader` | Apache Tika 通用解析（兜底） |
| `ExternalApiReader` | 调外部 API 解析（OCR / 自定义流水线） |

读取出来的 `Document` 已经带有元数据，配合 `TextChunker` 与 `SplitStrategy` 做分块。

## 内置 Embedding 提供方

| 类 | 服务 | 模式 |
| --- | --- | --- |
| `DashScopeTextEmbedding` | 阿里云百炼 DashScope | 文本 |
| `DashScopeMultiModalEmbedding` | 阿里云百炼 DashScope | 多模态（文本/图像） |
| `OpenAITextEmbedding` | OpenAI 兼容接口 | 文本 |
| `OllamaTextEmbedding` | Ollama 本地 | 文本 |
| `GeminiEmbeddingModel` | Google Gemini（Developer API / Vertex AI） | 文本（`gemini-embedding-001`）与多模态（`gemini-embedding-2`） |

`GeminiEmbeddingModel` 以可选依赖方式引入 `com.google.genai:google-genai`，使用 Gemini Embedding 时请在项目中显式添加该依赖。

也可以实现 `EmbeddingModel` 自行扩展。

## 在磁盘上缓存向量

缓存默认关闭。要跨进程重启复用向量，可用以下代码替换快速上手中的第 3 步。示例最多保留 10,000 个文件，总容量上限为 256 MiB。达到限制时优先淘汰最久未访问的条目。单条向量超过容量上限时跳过写入。任一上限传入 `null` 即可取消该项限制。

限额在写入向量时生效。文件数上限为零时，下次写入会清空已缓存的向量。容量上限为零时，缓存拒绝新写入，仍按文件数上限淘汰旧条目。保留下来的条目可以继续读取。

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

缓存键包含模型实现类、名称、维度、精确的文本或内嵌 Base64 内容，以及传入的配置。内置的 OpenAI、Ollama、DashScope 和 Gemini 模型还会自动加入服务端点的指纹。这样，即使两台服务器使用同一模型名称部署不同权重，也会分别缓存。URL 引用及其他不支持缓存的输入会直接交给原模型。

如果模型支持 `AudioBlock` 或 `VideoBlock`，缓存键会包含块类型、MIME 类型和 Base64 数据。视频的缓存键还包含 `fps`、`maxFrames`、`minPixels`、`maxPixels` 和 `totalPixels`。可向量化的媒体类型仍由原模型决定。

Gemini 还会按 API 版本、Vertex AI 模式、项目、区域和请求参数 `taskType`、`title`、`autoTruncate`、`documentOcr`、`audioTrackExtraction` 区分缓存。仅轮换 API 密钥仍可复用缓存。如果修改了 SDK 的全局默认服务地址，请在模型上显式设置 `baseUrl` 或传入部署标识。

如果多个部署共用同一端点，请传入稳定的标识，例如 `Map.of("deployment", "search-v2")`。其他会影响向量的参数（如模型修订版本）也应一并传入。不要传入凭据。自定义模型可以通过 `EmbeddingCacheIdentity` 提供参数，也可以由调用方传入。缓存键会分别保留这两组参数。

当模型声明的维度为正数时，缓存会忽略长度不匹配的已有向量。如果模型返回的向量长度不匹配，调用方仍会收到原始响应，缓存会跳过写入。

命中时，`EmbeddingResponse.isCacheHit()` 和 `EmbeddingUsage.isCacheHit()` 均返回 `true`，监听器收到的输入 token 数、总 token 数和模型调用耗时均为零。未命中时透传原始用量。若提供方没有报告用量，本次调用会跳过监听器。若缓存写入或淘汰时发生 I/O 错误，调用方仍会收到原始响应，模型不会被重复调用。

调用 `cache.clear()` 并订阅返回的 Mono 即可清空向量缓存。如果底层模型需要关闭，仍由调用方负责。

## 内置向量库适配

| 实现 | 部署 |
| --- | --- |
| `InMemoryStore` | 进程内（开发/测试用） |
| `PgVectorStore` | PostgreSQL + pgvector |
| `MilvusStore` | Milvus |
| `QdrantStore` | Qdrant |
| `ElasticsearchStore` | Elasticsearch（dense_vector） |

切换向量库只需要换一个 `VDBStoreBase` 实现，传给 `SimpleKnowledge.builder().embeddingStore(...)`。

## 检索参数

`RetrieveConfig` 控制检索行为：

| 字段 | 说明 |
| --- | --- |
| `limit` | TopK |
| `scoreThreshold` | 最低分数阈值（0~1） |
| `metadata` | 按文档 metadata 做过滤 |

## 与 Agent 集成

```java
ReActAgent agent = ReActAgent.builder()
    .name("Assistant")
    .model(model)
    .knowledge(knowledge)
    .ragMode(RAGMode.AGENTIC)   // Agent 自行决定何时检索
    .build();
```
