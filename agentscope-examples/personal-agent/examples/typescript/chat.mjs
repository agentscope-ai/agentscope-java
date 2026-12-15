// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { AgentScopeClient } from "../../sdk/typescript/dist/index.js";

const [id, ...message] = process.argv.slice(2);
if (!id)
  throw new Error(
    "Usage: node examples/typescript/chat.mjs new|SESSION_ID [message]",
  );
const client = new AgentScopeClient();
const session =
  id === "new"
    ? await client.createSession({
        title: "Personal Agent",
        agentId:
          (await client.capabilities()).backend === "managed"
            ? process.env.AGENTSCOPE_AGENT
            : undefined,
      })
    : await client.resumeSession(id);
const snapshot = await session.snapshot();
console.log(snapshot);
if (message.length) {
  const requestId = crypto.randomUUID();
  console.log("requestId", requestId);
  const turn = await session.submit(message.join(" "), { requestId });
  console.log("turnId", turn.turnId);
  for await (const update of turn.stream({
    cursor: snapshot.cursor,
    sequence: snapshot.sequence,
  })) {
    console.log(update);
  }
  console.log(await turn.status());
}
