const scope = document.querySelector("#scope");
const status = document.querySelector("#status");
const jobs = document.querySelector("#jobs");
const more = document.querySelector("#more");
const detail = document.querySelector("#detail");
let view;

async function request(operation, payload) {
    const response = await fetch("/api", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ version: "durable.v1", operation, payload })
    });
    const body = await response.json();
    if (!response.ok) throw new Error(body.message ?? "Durable request failed");
    return body.result;
}

function node(tag, text) {
    const result = document.createElement(tag);
    result.textContent = text;
    return result;
}

function report(current, error) {
    if (view === current) status.textContent = error.message;
}

async function load(current, append = false) {
    const page = await request("listJobs", {
        ...current.parent, status: null, cursor: append ? current.cursor : null, limit: 50
    });
    if (view !== current) return;
    current.cursor = page.cursor;
    more.hidden = page.cursor === null;
    if (!append) jobs.replaceChildren();
    for (const job of page.items) {
        const row = document.createElement("tr");
        const action = node("button", job.jobId);
        action.addEventListener("click", () => {
            current.selected = job.jobId;
            current.selectedTurn = null;
            inspect(current).catch(error => report(current, error));
        });
        const name = document.createElement("td");
        name.append(action);
        const remote = job.remote;
        row.append(name, node("td", job.status), node("td",
            remote ? remote.status + (remote.confirmed ? "" : " (unconfirmed)") : "—"));
        jobs.append(row);
    }
    status.textContent = jobs.children.length ? "" : "No jobs on this Thread.";
    if (current.selected) await inspect(current);
}

async function inspect(current) {
    const jobId = current.selected;
    const sequence = ++current.inspection;
    let job = await request("getJob", { ...current.parent, jobId, turnId: current.selectedTurn ?? null });
    const childScope = { session: job.child.thread.session, threadId: job.child.thread.threadId };
    const jobTurns = [];
    let cursor = null;
    do {
        const page = await request("listTurns", { ...childScope, cursor, limit: 100 });
        if (view !== current || sequence !== current.inspection) return;
        jobTurns.push(...page.items.filter(turn => turn.parent?.executionId === jobId));
        cursor = page.cursor;
    } while (cursor);
    const inactive = new Set(["QUEUED", "SUCCEEDED", "FAILED", "CANCELLED", "CONVERTED"]);
    const active = jobTurns.find(turn => !inactive.has(turn.status));
    if (!current.selectedTurn && active && active.turnId !== job.child.turnId) {
        job = await request("getJob", { ...current.parent, jobId, turnId: active.turnId });
    }
    const child = {
        ...childScope,
        turnId: job.child.turnId
    };
    const interactions = job.interactionIds.length ? await request("interactions", child) : [];
    if (view !== current || sequence !== current.inspection) return;
    detail.replaceChildren(node("h2", job.jobId), node("p", job.status));
    const turnSelect = document.createElement("select");
    const choices = new Map(jobTurns.map(turn => [turn.turnId, turn.status]));
    choices.set(child.turnId, job.status);
    for (const [turnId, turnStatus] of choices) {
        const option = node("option", turnId + " (" + turnStatus + ")");
        option.value = turnId;
        turnSelect.append(option);
    }
    turnSelect.value = child.turnId;
    turnSelect.addEventListener("change", () => {
        current.selectedTurn = turnSelect.value;
        inspect(current).catch(error => report(current, error));
    });
    const turnLabel = node("label", "Child Turn");
    turnLabel.append(turnSelect);
    detail.append(turnLabel);
    if (job.error) detail.append(node("p", job.error));
    if (job.output !== null) detail.append(node("pre", JSON.stringify(job.output, null, 2)));
    for (const interaction of interactions) {
        if (interaction.automatic || interaction.status !== "pending") continue;
        const row = document.createElement("section");
        row.append(node("h3", interaction.call?.name ?? interaction.kind));
        if (interaction.call) row.append(node("pre", JSON.stringify(interaction.call.arguments, null, 2)));
        const actions = document.createElement("div");
        actions.className = "actions";
        if (interaction.kind === "confirmation") {
            actions.append(responseButton("Approve", () => true), responseButton("Deny", () => false));
        } else {
            const field = document.createElement("textarea");
            const label = node("label", "Tool result (JSON)");
            label.append(field);
            actions.append(label, responseButton("Send result", () => JSON.parse(field.value)));
        }
        row.append(actions);
        detail.append(row);

        function responseButton(label, value) {
            const button = node("button", label);
            button.addEventListener("click", async () => {
                for (const control of actions.querySelectorAll("button")) control.disabled = true;
                try {
                    const response = value();
                    const key = JSON.stringify([child, interaction.id, response]);
                    if (!current.requests.has(key)) current.requests.set(key, crypto.randomUUID());
                    await request("control", {
                        session: child.session, threadId: child.threadId,
                        command: {
                            turnId: child.turnId, requestId: current.requests.get(key),
                            kind: "RESPOND", target: interaction.id, value: response,
                            expectedRevision: 0
                        }
                    });
                    if (view === current) status.textContent = "Response accepted.";
                    await inspect(current);
                } catch (error) {
                    report(current, error);
                } finally {
                    for (const control of actions.querySelectorAll("button")) control.disabled = false;
                }
            });
            return button;
        }
    }
}

async function connect(current) {
    current.events?.close();
    const snapshot = await request("snapshot", { session: current.parent.session });
    if (view !== current) return;
    const query = new URLSearchParams({ ...current.parent.session, cursor: snapshot.cursor });
    const events = new EventSource("/events?" + query);
    current.events = events;
    events.addEventListener("durable", ({ data }) => {
        const type = JSON.parse(data).type;
        if (!/^(turn\.|interaction\.|x\.remote-subagent\.)/.test(type)) return;
        clearTimeout(current.refresh);
        current.refresh = setTimeout(() => load(current).catch(error => report(current, error)), 150);
    });
    events.addEventListener("resync", () => connect(current).catch(error => report(current, error)));
    await load(current);
}

scope.addEventListener("submit", event => {
    event.preventDefault();
    view?.events?.close();
    clearTimeout(view?.refresh);
    const fields = new FormData(scope);
    view = {
        parent: {
            session: { namespace: fields.get("namespace").trim(), sessionId: fields.get("sessionId").trim() },
            threadId: fields.get("threadId").trim()
        },
        cursor: null, inspection: 0, requests: new Map()
    };
    const current = view;
    jobs.replaceChildren();
    detail.replaceChildren();
    more.hidden = true;
    status.textContent = "Loading…";
    connect(current).catch(error => report(current, error));
});

more.addEventListener("click", () => {
    const current = view;
    more.disabled = true;
    load(current, true).catch(error => report(current, error)).finally(() => {
        more.disabled = false;
    });
});
