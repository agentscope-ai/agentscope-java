// Presentation consumes only Durable public snapshots. Cursors remain opaque.
export const terminal = turn => ['SUCCEEDED', 'FAILED', 'CANCELLED', 'CONVERTED'].includes(turn.status);
export const activeTurn = snapshot => (snapshot?.turns || []).find(turn => !terminal(turn));
export const pendingInteractions = snapshot => {
    const signals = Object.values(snapshot?.projection?.signals || {});
    return Object.values(snapshot?.projection?.interactions || {})
        .filter(item => item.status === 'pending' && !item.automatic && !signals.some(signal =>
            signal.turnId === item.turnId && signal.key === item.key && signal.status !== 'withdrawn'));
};
export function appendMessagePreview(previous, delta) {
    const { messageId, attempt, revision, text } = delta.data;
    if (!messageId || typeof text !== 'string') return previous;
    let prefix = '';
    if (previous?.messageId === messageId && previous.turnId === delta.turnId) {
        if (attempt < previous.attempt || (attempt === previous.attempt && revision < previous.revision)) return previous;
        if (attempt === previous.attempt && revision === previous.revision) prefix = previous.text;
    }
    return { turnId: delta.turnId, messageId, attempt, revision, text: (prefix + text).slice(-8192) };
}

export function items(snapshot, preview) {
    const projection = snapshot?.projection || {};
    const messages = Object.values(projection.messages || {}).map(value => ({
        ...value, id: value.messageId, kind: 'message',
        role: value.message?.role || 'assistant',
        content: value.message?.content || [{ type: 'text', text: value.text }],
        status: value.complete ? 'completed' : 'generating'
    })).filter(value => value.content.length > 0);
    const tools = Object.entries(projection.tools || {}).map(([id, value]) => ({
        ...value, id, kind: 'tool', status: value.data.status
    }));
    const ordered = [...messages, ...tools].sort((a, b) => {
        const left = BigInt(a.sequence), right = BigInt(b.sequence);
        return left < right ? -1 : left > right ? 1 : 0;
    });
    if (preview && snapshot?.turns.some(turn => turn.turnId === preview.turnId && !terminal(turn))) {
        const existing = messages.find(item => item.id === preview.messageId);
        const content = [{type: 'text', text: preview.text}];
        if (!existing) ordered.push({kind: 'message', id: preview.messageId, role: 'assistant', status: 'generating', content});
        else if (!existing.complete) existing.content = content;
    }
    return ordered;
}
