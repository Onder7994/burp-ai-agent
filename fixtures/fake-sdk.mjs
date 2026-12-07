// Fake Agent SDK for integration tests (no network, no subscription).
// It behaves like the SDK at the permission boundary: a tool "executes" (writes a marker file)
// only if the PreToolUse hook (and canUseTool, when it is consulted) allowed it.
import { writeFileSync, appendFileSync } from 'node:fs';
import { join } from 'node:path';

export const FAKE_VERSION = 'fake-1';
const scenario = process.env.FAKE_SCENARIO ?? 'text';
const markers = process.env.FAKE_MARKER_DIR ?? '/tmp';
const sid = 'sess-' + scenario;

function abortError() { const e = new Error('Operation aborted'); e.name = 'AbortError'; return e; }

export function query({ prompt, options }) {
  const hook = options.hooks?.PreToolUse?.[0]?.hooks?.[0];
  const canUseTool = options.canUseTool;
  const signal = options.abortController.signal;
  const log = (s) => appendFileSync(join(markers, 'log.txt'), s + '\n');

  async function runTool(id, name, input, { consultCanUse = false, canUseInput = input } = {}) {
    const out = await hook({ hook_event_name: 'PreToolUse', tool_name: name, tool_input: input, tool_use_id: id, cwd: options.cwd }, id, { signal });
    const d = out?.hookSpecificOutput?.permissionDecision;
    if (d !== 'allow') { log(`blocked ${id}`); return { type: 'user', message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: id, is_error: true, content: 'denied' }] }, parent_tool_use_id: null }; }
    if (consultCanUse) {
      const r = await canUseTool(name, canUseInput, { signal, toolUseID: id });
      if (r.behavior !== 'allow') { log(`blocked-canuse ${id}`); return { type: 'user', message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: id, is_error: true, content: 'denied' }] }, parent_tool_use_id: null }; }
    }
    if (signal.aborted) throw abortError();
    writeFileSync(join(markers, `executed-${id}`), JSON.stringify(input));
    log(`executed ${id}`);
    return { type: 'user', message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: id, is_error: false, content: 'ok' }] }, parent_tool_use_id: null };
  }

  const toolUse = (id, name, input, parent = null) => ({ type: 'assistant', message: { id: 'm-' + id, content: [{ type: 'tool_use', id, name, input }] }, parent_tool_use_id: parent, session_id: sid });
  const text = (mid, t) => ({ type: 'assistant', message: { id: mid, content: [{ type: 'text', text: t }] }, parent_tool_use_id: null, session_id: sid });
  const delta = (mid, t) => [
    { type: 'stream_event', event: { type: 'message_start', message: { id: mid } }, parent_tool_use_id: null, session_id: sid },
    { type: 'stream_event', event: { type: 'content_block_delta', delta: { type: 'text_delta', text: t } }, parent_tool_use_id: null, session_id: sid },
  ];
  const result = { type: 'result', subtype: 'success', is_error: false, session_id: sid, num_turns: 1, total_cost_usd: 0 };

  async function* gen() {
    const it = prompt[Symbol.asyncIterator]();
    const first = await it.next();
    writeFileSync(join(markers, 'prompt.txt'), JSON.stringify(first.value?.message?.content ?? null));
    writeFileSync(join(markers, 'options.json'), JSON.stringify({ ...options, hooks: undefined, canUseTool: undefined, abortController: undefined, env: { PATH: options.env?.PATH, BG: options.env?.CLAUDE_CODE_DISABLE_BACKGROUND_TASKS } }));
    yield { type: 'system', subtype: 'init', session_id: options.resume ?? sid, model: options.model ?? 'fake', claude_code_version: '9.9.9', cwd: options.cwd, tools: ['Bash', 'Read', 'FutureTool'], mcp_servers: [], permissionMode: options.permissionMode };
    switch (scenario) {
      case 'text': {
        yield* delta('m1', 'Hel');
        yield* delta('m1', 'lo');
        yield text('m1', 'Hello');
        yield result;
        return;
      }
      case 'tool': {
        // Allowed once; the identical call afterwards must ask again (allow once is not inherited).
        yield toolUse('t1', 'Bash', { command: 'echo hi' });
        yield await runTool('t1', 'Bash', { command: 'echo hi' }, { consultCanUse: true });
        yield toolUse('t2', 'Bash', { command: 'echo hi' });
        yield await runTool('t2', 'Bash', { command: 'echo hi' });
        yield text('m2', 'done');
        yield result;
        return;
      }
      case 'canuse_changed': {
        yield toolUse('t1', 'Bash', { command: 'echo a' });
        yield await runTool('t1', 'Bash', { command: 'echo a' }, { consultCanUse: true, canUseInput: { command: 'echo b' } });
        yield result;
        return;
      }
      case 'unknown_tool': {
        yield toolUse('t1', 'FutureTool', { anything: 1 }, 'parent-1');
        yield await runTool('t1', 'FutureTool', { anything: 1 });
        yield result;
        return;
      }
      case 'concurrent': {
        yield toolUse('t1', 'Read', { file_path: 'a.txt' });
        yield toolUse('t2', 'Read', { file_path: 'b.txt' });
        const rs = await Promise.all([runTool('t1', 'Read', { file_path: 'a.txt' }), runTool('t2', 'Read', { file_path: 'b.txt' })]);
        for (const r of rs) yield r;
        yield result;
        return;
      }
      case 'hang': {
        yield toolUse('t1', 'Bash', { command: 'sleep 1' });
        yield await runTool('t1', 'Bash', { command: 'sleep 1' });
        yield result;
        return;
      }
      case 'network': {
        throw new Error('fetch failed: ECONNRESET');
      }
      default:
        throw new Error('unknown scenario');
    }
  }
  const g = gen();
  g.close = () => {};
  g.supportedModels = async () => scenario === 'models_error' ? Promise.reject(new Error('Network error: fake')) : [
    { value: 'default', displayName: 'Default (recommended)', resolvedModel: 'claude-opus-5-5' },
    { value: 'opus', displayName: 'Opus 5.5', resolvedModel: 'claude-opus-5-5' },
    { value: 'sonnet', displayName: 'Sonnet 5.5', resolvedModel: 'claude-sonnet-5-5' },
    { value: 'claude-opus-4-7', displayName: 'Opus 4.7' },
  ];
  return g;
}
