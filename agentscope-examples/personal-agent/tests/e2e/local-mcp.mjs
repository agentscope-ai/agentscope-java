// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { createServer } from "node:http";
import { once } from "node:events";

// Streamable HTTP fixture. The Java host uses the actual MCP client and transport.
export async function mcpFixture(expectedAuth) {
  const calls = [];
  const server = createServer(async (req, res) => {
    if (req.method !== "POST" || req.url !== "/mcp") {
      res.writeHead(405);
      res.end();
      return;
    }
    if (expectedAuth && req.headers.authorization !== expectedAuth) {
      res.writeHead(401);
      res.end();
      return;
    }
    let body = "";
    for await (const data of req) body += data;
    const { id, method, params } = JSON.parse(body);
    if (id == null) {
      res.writeHead(202);
      res.end();
      return;
    }
    const result = answer(method, params, calls);
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ jsonrpc: "2.0", id, result }));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  return {
    url: "http://127.0.0.1:" + server.address().port + "/mcp",
    calls,
    close() {
      server.close();
      server.closeAllConnections();
    },
  };
}

function answer(method, params, calls) {
  let result;
  switch (method) {
    case "initialize":
      result = {
        protocolVersion: params.protocolVersion,
        capabilities: { tools: {} },
        serverInfo: { name: "personal-test", version: "1.0" },
      };
      break;
    case "tools/list":
      result = {
        tools: ["echo", "not_selected"].map((name) => ({
          name,
          description: "Echo an approved value",
          inputSchema: {
            type: "object",
            properties: { value: { type: "string" } },
            required: ["value"],
          },
        })),
      };
      break;
    case "tools/call":
      calls.push(params);
      result = {
        content: [
          { type: "text", text: "fixture-result:" + params.arguments.value },
        ],
      };
      break;
    default:
      result = {};
  }

  return result;
}
if (process.argv[2] === "--stdio") {
  const { createInterface } = await import("node:readline");
  for await (const line of createInterface({ input: process.stdin })) {
    const { id, method, params } = JSON.parse(line);
    if (id != null)
      console.log(
        JSON.stringify({
          jsonrpc: "2.0",
          id,
          result: answer(method, params, []),
        }),
      );
  }
}
