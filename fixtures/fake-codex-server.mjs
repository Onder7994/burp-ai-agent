// Fake `codex app-server` for integration tests (no network, no subscription).
// Speaks the JSON-RPC subset the Codex adapter uses. A tool "executes" (writes a marker file)
// only if the client accepted the approval request for it.
import { createInterface } from 'node:readline';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';

const scenario = process.env.FAKE_SCENARIO ?? 'text';
const markers = process.env.FAKE_MARKER_DIR ?? '/tmp';
let thread = 'thread-' + scenario;
let nextId = 1000;
const waiting = new Map();
let turnDone = null;

const out = (o) => process.stdout.write(JSON.stringify(o) + '\n');
const note = (method, params) => out({ method, params });
const ask = (method, params) => new Promise((resolve) => { const id = nextId++; waiting.set(id, resolve); out({ id, method, params }); });
const item = (i) => ({ threadId: thread, turnId: 'turn-1', item: i });
const message = (id, text) => {
  note('item/agentMessage/delta', { threadId: thread, turnId: 'turn-1', itemId: id, delta: text.slice(0, 3) });
  note('item/agentMessage/delta', { threadId: thread, turnId: 'turn-1', itemId: id, delta: text.slice(3) });
  note('item/completed', item({ type: 'agentMessage', id, text }));
};
const finish = (status, error = null) => { note('turn/completed', { threadId: thread, turn: { id: 'turn-1', status, error, items: [] } }); turnDone?.(); };

async function command(id, command) {
  const cmd = { type: 'commandExecution', id, command: `/bin/bash -lc '${command}'`, cwd: '/w', status: 'inProgress', commandActions: [] };
  note('item/started', item(cmd));
  const r = await ask('item/commandExecution/requestApproval', { threadId: thread, turnId: 'turn-1', itemId: id, command: cmd.command, cwd: '/w', reason: null });
  const ok = r.result?.decision === 'accept';
  if (ok) writeFileSync(join(markers, `executed-${id}`), command);
  note('item/completed', item({ ...cmd, status: ok ? 'completed' : 'declined', aggregatedOutput: ok ? 'ok' : '', exitCode: ok ? 0 : null }));
}

async function turn() {
  switch (scenario) {
    case 'text':
      message('m1', 'Hello');
      return finish('completed');
    case 'tool':
      await command('c1', 'echo hi');
      await command('c2', 'echo hi');
      message('m2', 'done');
      return finish('completed');
    case 'file': {
      const fc = { type: 'fileChange', id: 'f1', changes: [{ path: '/w/reports/r.md', kind: { type: 'add' }, diff: '+x' }], status: 'inProgress' };
      note('item/started', item(fc));
      const r = await ask('item/fileChange/requestApproval', { threadId: thread, turnId: 'turn-1', itemId: 'f1', reason: null });
      if (r.result?.decision === 'accept') writeFileSync(join(markers, 'executed-f1'), 'x');
      note('item/completed', item({ ...fc, status: r.result?.decision === 'accept' ? 'completed' : 'declined' }));
      return finish('completed');
    }
    case 'unsupported': {
      const r = await ask('item/tool/call', { threadId: thread, turnId: 'turn-1', callId: 'd1', tool: 'x', arguments: {} });
      if (!r.error) writeFileSync(join(markers, 'executed-d1'), 'x');
      return finish('completed');
    }
    case 'hang':
      await command('c1', 'sleep 1');
      return finish('completed');
    case 'limit':
      note('error', { threadId: thread, turnId: 'turn-1', willRetry: false, error: { message: 'You have hit your usage limit', codexErrorInfo: 'usageLimitExceeded' } });
      return finish('failed', { message: 'You have hit your usage limit', codexErrorInfo: 'usageLimitExceeded' });
    default:
      return finish('failed', { message: 'unknown scenario', codexErrorInfo: 'other' });
  }
}

createInterface({ input: process.stdin }).on('line', (line) => {
  const m = JSON.parse(line);
  if (m.method === undefined) { waiting.get(m.id)?.(m); waiting.delete(m.id); return; }
  const reply = (result) => out({ id: m.id, result });
  switch (m.method) {
    case 'initialize': return reply({ userAgent: 'burp-ai-agent/9.9.9', codexHome: '/x', platformFamily: 'unix', platformOs: 'linux' });
    case 'initialized': return;
    case 'config/read': return reply({ config: { mcp_servers: { burp: { command: 'x' } } } });
    case 'model/list':
      return reply(scenario === 'models_error' ? undefined : { data: [{ id: 'gpt-x', model: 'gpt-x', displayName: 'GPT-X', hidden: false }, { id: 'gpt-hidden', model: 'gpt-hidden', displayName: 'H', hidden: true }], nextCursor: null });
    case 'thread/start':
    case 'thread/resume':
      writeFileSync(join(markers, 'options.json'), JSON.stringify({ method: m.method, ...m.params }));
      if (m.method === 'thread/resume' && m.params.threadId === 'missing') return out({ id: m.id, error: { code: -32600, message: 'no rollout found for thread id missing' } });
      if (m.params.threadId) thread = m.params.threadId;
      return reply({ thread: { id: m.params.threadId ?? thread, cliVersion: '9.9.9' }, model: m.params.model ?? 'gpt-default', cwd: m.params.cwd, approvalPolicy: m.params.approvalPolicy });
    case 'turn/start':
      writeFileSync(join(markers, 'prompt.txt'), JSON.stringify(m.params.input));
      reply({ turn: { id: 'turn-1', status: 'inProgress', items: [] } });
      note('turn/started', { threadId: thread, turn: { id: 'turn-1' } });
      turn();
      return;
    case 'turn/interrupt':
      reply({});
      for (const [id, resolve] of waiting) { waiting.delete(id); resolve({ result: { decision: 'cancel' } }); }
      return finish('interrupted');
    default:
      return out({ id: m.id, error: { code: -32601, message: 'unknown method' } });
  }
});
