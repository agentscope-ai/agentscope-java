# AgentScope Java Examples

This directory contains examples demonstrating core features of AgentScope Java framework.

## Managed Agents and Personal Agent

- [Managed Agents](managed-agents/README.md) ([中文](managed-agents/README_zh.md)) runs the console, Gateway, Agent Service with embedded Durable, and Tool Worker through Docker Compose. The `managed-agents` Maven profile builds the services and Java SDK with this checkout.
- [Personal Agent](personal-agent/README.md) ([中文](personal-agent/README_zh.md)) runs a local Java Harness with Durable or connects to Managed Agents. The TypeScript SDK, CLI and ACP share sessions in either mode. Managed sessions also work in Web Chat.

## Complete chat application

[Session Chat](agents/agentscope-chat/README.md) ([中文](agents/agentscope-chat/README_zh.md)) is a standalone Web Chat for durable history, live events, SSE reconnection and checkpoint continuation. It runs with an offline demo model by default, with no API key or frontend build required.

```bash
# From the agentscope-java repository root
mvn -pl agentscope-examples/agents/agentscope-chat -am package -DskipTests
java -jar agentscope-examples/agents/agentscope-chat/target/agentscope-chat.jar
```

Open http://127.0.0.1:8087 and follow the walkthrough in its README.

## Durable execution examples

[Durable examples](durable/README.en.md) ([中文](durable/README.md)) cover persistent
task admission, restart recovery, HTTP/SSE access, and independent Brain/Hands
execution. The quickstart uses an offline model and needs no API key:

```bash
# From the repository root
bash agentscope-examples/durable/integrated/quickstart/run.sh
```

## Super Agent

The [Super Agent example](super-agent/README.en.md) ([中文](super-agent/README.md)) follows customer service ticket **CS-0317** across a restart. A merchant reports a missing order in a CSV export. The router delegates to four workers and returns the verified row count and CSV header to the same ticket.

```bash
bash agentscope-examples/super-agent/run.sh
```

## 🚀 Quick Start

### Prerequisites

- **JDK 17** or higher
- **Maven 3.6+**
- **DashScope API Key** - Get one at https://dashscope.console.aliyun.com/apiKey

### Build Examples

```bash
# From project root, build and install the main library
cd agentscope-core
mvn clean install

# Build examples
cd agentscope-examples
mvn compile
```

### Environment Setup

Set your API key (optional - examples will prompt for it if not set):

```bash
export DASHSCOPE_API_KEY=your_api_key_here
```

## 📚 Examples Overview

| Example | Description | Core Concepts | Run Command |
|---------|-------------|---------------|-------------|
| **BasicChatExample** | Simplest agent conversation | Agent, Model, Memory | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.quickstart.BasicChatExample"` |
| **ToolCallingExample** | Equipping agents with tools | @Tool, Toolkit, Tool calling | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.tool.ToolCallingExample"` |
| **StructuredOutputExample** | Generate typed structured output | Structured output, Schema validation | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.structuredoutput.StructuredOutputExample"` |
| **ToolGroupExample** | Autonomous tool group management | Meta-tool, Tool groups, Self-activation | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.tool.ToolGroupExample"` |
| **McpStdioExample** | Local MCP server integration | MCP, StdIO transport | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.mcp.McpStdioExample"` |
| **McpSseExample** | Remote MCP server integration | MCP, SSE transport | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.mcp.McpSseExample"` |
| **McpStreamableHttpExample** | Remote MCP server integration | MCP, Streamable HTTP | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.mcp.McpStreamableHttpExample"` |
| **CustomizedMiddlewareExample** | Monitoring agent execution | Middleware, Lifecycle interception | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.middleware.CustomizedMiddlewareExample"` |
| **StreamingWebExample** | Spring Boot + SSE streaming | Web API, Real-time streaming | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.streaming.StreamingWebExample"` |
| **StateExample** | Persistent conversations | AgentStateStore, State management | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.state.StateExample"` |
| **InterruptionExample** | Agent interruption mechanism | User interruption, Recovery | `mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.hitl.InterruptionExample"` |

## 📖 Detailed Examples

### 1. BasicChatExample

The simplest way to create and chat with an agent.

```bash
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.quickstart.BasicChatExample"
```

**What you'll learn:**
- Creating a ReActAgent
- Configuring Model, Memory, and Formatter
- Interactive conversation

**Try asking:**
- "Hello, introduce yourself"
- "What can you help me with?"

---

### 2. ToolCallingExample

Learn how to give agents access to tools.

```bash
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.tool.ToolCallingExample"
```

**What you'll learn:**
- Defining tools with `@Tool` annotation
- Registering tools to Toolkit
- Agent automatically calling tools

**Try asking:**
- "What time is it in Tokyo?"
- "Calculate 123 * 456"
- "Search for 'artificial intelligence'"

---

### 3. StructuredOutputExample

Generate structured, typed output from natural language queries.

```bash
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.structuredoutput.StructuredOutputExample"
```

**What you'll learn:**
- Defining structured output schema using Java classes
- Requesting structured responses from agents
- Extracting and validating typed data

**How it works:**
This example demonstrates three use cases:

1. **Product Requirements Extraction**
   - Input: Natural language product description
   - Output: Structured `ProductRequirements` object with type, brand, specs, budget, features

2. **Contact Information Extraction**
   - Input: Text containing contact details
   - Output: Structured `ContactInfo` object with name, email, phone, company

3. **Sentiment Analysis**
   - Input: Customer review text
   - Output: Structured `SentimentAnalysis` object with sentiment, scores, topics, summary

**Example output:**
```
=== Example 1: Product Information ===
Query: I'm looking for a laptop. I need at least 16GB RAM, prefer Apple brand...

Extracted structured data:
  Product Type: laptop
  Brand: Apple
  Min RAM: 16 GB
  Max Budget: $2000.0
  Features: [lightweight, travel-friendly]
```

**Key features:**
- ✅ Type-safe data extraction
- ✅ Automatic schema generation from Java classes
- ✅ Works with any model supporting tool calling
- ✅ No need for manual JSON parsing

---

### 4. ToolGroupExample

Agent autonomously managing tool groups using meta-tool.

```bash
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.tool.ToolGroupExample"
```

**What you'll learn:**
- Creating tool groups to organize tools
- Agent autonomously activating tool groups using `reset_equipped_tools` meta-tool
- Agent deciding which tools to activate based on task requirements

**How it works:**
- All tool groups start as **INACTIVE**
- The agent has access to the `reset_equipped_tools` meta-tool
- When you give the agent a task, it will:
  1. Determine which tool groups are needed
  2. Call `reset_equipped_tools` to activate those groups
  3. Use the tools from the activated groups

**Example prompts to try:**

1. **Single tool group activation:**
   ```
   You> Calculate the factorial of 5
   ```
   Watch: Agent activates `math_ops`, then uses `factorial` tool

2. **Different tool group:**
   ```
   You> Ping google.com
   ```
   Watch: Agent activates `network_ops`, then uses `ping` tool

3. **Another tool group:**
   ```
   You> List files in /tmp
   ```
   Watch: Agent activates `file_ops`, then uses `list_files` tool

4. **Multiple tool groups in one task:**
   ```
   You> Calculate factorial of 7 and then ping github.com
   ```
   Watch: Agent activates both `math_ops` and `network_ops`

5. **Complex multi-group task:**
   ```
   You> Check if 17 is prime, then list files in /tmp
   ```
   Watch: Agent activates `math_ops` and `file_ops`

This example demonstrates **autonomous tool management** - the agent intelligently decides which tools to enable based on your request!

---

### 5. MCP Examples

Connect to external tool servers using Model Context Protocol (MCP).

```bash
# Local subprocess over stdin/stdout
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.mcp.McpStdioExample"

# Remote server over Server-Sent Events
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.mcp.McpSseExample"

# Remote server over Streamable HTTP
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.mcp.McpStreamableHttpExample"
```

**Prerequisites:**
Install an MCP server:
```bash
npm install -g @modelcontextprotocol/server-filesystem
```

For remote transports, set `MCP_SSE_URL` or `MCP_HTTP_URL` before running the corresponding
example. Optional credentials can be provided with `MCP_SSE_TOKEN` or `MCP_HTTP_API_KEY`.

**What you'll learn:**
- Connecting to MCP servers (StdIO, SSE, HTTP)
- Using external tools from MCP servers
- Selecting the appropriate MCP transport for local or remote servers

**Try asking:**
- "List files in /tmp"
- "Read the content of /tmp/test.txt"

---

### 6. CustomizedMiddlewareExample (formerly HookExample)

Monitor and intercept agent execution in real-time.

```bash
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.middleware.CustomizedMiddlewareExample"
```

**What you'll learn:**
- Intercepting agent, reasoning, and acting stages with `MiddlewareBase`
- Streaming output monitoring
- Tool execution tracking
- ToolEmitter for progress updates

**Try asking:**
- "Process the customer dataset"

You'll see detailed logs of:
- Agent start
- Reasoning chunks (streaming)
- Tool calls and results
- Progress updates
- Completion

---

### 7. StreamingWebExample

Spring Boot web application with Server-Sent Events (SSE) streaming.

```bash
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.streaming.StreamingWebExample"
```

**What you'll learn:**
- Building a Spring Boot REST API with reactive endpoints
- Real-time streaming with Server-Sent Events (SSE)
- Hook-based response collection for streaming
- Session persistence in web environment

**How to use:**
After starting the server, open your browser or use curl:

```bash
# Simple query
curl -N "http://localhost:8080/chat?message=Hello"

# With session persistence
curl -N "http://localhost:8080/chat?message=What%20is%20AI?&sessionId=my-session"

# Or open in browser
http://localhost:8080/chat?message=Hello
```

You'll see the agent's response streaming in real-time, character by character.

---

### 8. StateExample

Maintain persistent conversation history across runs.

```bash
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.state.StateExample"
```

**What you'll learn:**
- Using `JsonFileAgentStateStore` for persistence
- Automatically saving and loading `AgentState`
- Resuming a conversation with the same session ID

**Try this flow:**
```
# First run
Enter session ID: alice_session
You> My name is Alice and I love pizza

# Second run (same session ID)
Enter session ID: alice_session
You> What's my name and what do I like?
Agent> Your name is Alice and you love pizza!
```

---

### 9. InterruptionExample

Gracefully interrupt long-running agent tasks.

```bash
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.hitl.InterruptionExample"
```

**What you'll learn:**
- User-initiated interruption
- Cooperative interruption mechanism
- Fake tool results generation
- Graceful recovery

The example automatically demonstrates interruption by starting a long task and interrupting it after 2 seconds.

---

## 🛠️ Common Operations

### Running a Specific Example

```bash
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.quickstart.BasicChatExample"
```

### Debugging Examples

Add debug logging:
```bash
mvn exec:java -pl documentation -Dexec.mainClass="io.agentscope.examples.documentation2.quickstart.BasicChatExample" \
  -Dorg.slf4j.simpleLogger.defaultLogLevel=debug
```

### Code Formatting

```bash
mvn spotless:apply
```

## 📝 API Key Configuration

Examples support two ways to provide API keys:

1. **Environment Variable** (recommended):
   ```bash
   export DASHSCOPE_API_KEY=your_key_here
   mvn exec:java -pl documentation -Dexec.mainClass="..."
   ```

2. **Interactive Input**:
   If environment variable is not set, examples will prompt you to enter the API key.

## 🤔 Troubleshooting

### "DASHSCOPE_API_KEY not found"

Set the environment variable:
```bash
export DASHSCOPE_API_KEY=sk-xxx
```

Or the example will prompt you to enter it interactively.

### MCP Server Connection Failed

For `McpStdioExample`, ensure the MCP server is installed:
```bash
# For filesystem server
npm install -g @modelcontextprotocol/server-filesystem

# For git server
npm install -g @modelcontextprotocol/server-git
```

### Compilation Errors

Make sure you've built the main library first:
```bash
cd /path/to/agentscope-core
mvn clean install
```

## 📚 Additional Resources

- [AgentScope Java Documentation](https://java.agentscope.io/)
- [API Reference](../docs/)
- [CONTEXT.md](../CONTEXT.md) - Development guidelines

## 💡 Contributing

When adding new examples:

1. Keep each example focused on a single feature
2. Add clear documentation and comments
3. Include interactive prompts for configuration
4. Follow the existing code style
5. Run `mvn spotless:apply` before committing

## 📄 License

Apache License 2.0 - See [LICENSE](../LICENSE) for details.
