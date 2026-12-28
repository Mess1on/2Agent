#!/usr/bin/env node
// Pi owns the active turn and invokes Android tools. Android owns the provider,
// durable history (including media) and the final live permission check.
import { createInterface } from 'node:readline';
import { runAgentLoop } from '@earendil-works/pi-agent-core';
import { createAssistantMessageEventStream } from '@earendil-works/pi-ai';

const input = createInterface({input: process.stdin, crlfDelay: Infinity, terminal: false});
const lines = input[Symbol.asyncIterator]();
const object = v => v !== null && typeof v === 'object' && !Array.isArray(v);
const hash = s => process.getBuiltinModule('node:crypto').createHash('sha256').update(s).digest('hex');
class ProtocolError extends Error {}
function check(ok, message) { if (!ok) throw new ProtocolError(message); }
let turn = 0, v2 = false, exchanged = false, receipt;
function emit(type, fields = {}) {
  const stamp = v2 ? {protocol: 2, engine: 'pi', turn} : {};
  process.stdout.write(JSON.stringify({type, ...stamp, ...fields}) + '\n');
}
async function read(type) {
  const {done, value} = await lines.next();
  check(!done, `expected ${type}, got EOF`);
  let packet;
  try { packet = JSON.parse(value); }
  catch { throw new ProtocolError('invalid JSON'); }
  check(object(packet) && packet.type === type, `expected ${type}`);
  if (v2) check(packet.turn === turn, 'stale turn');
  return packet;
}
function textOf(packet) {
  check(typeof packet.text === 'string' || (!v2 && packet.text == null), 'invalid text');
  return packet.text ?? '';
}

const tools = new Map(), rawCalls = new Map();
function proxy(name, description = '', schema = {}) {
  check(typeof name === 'string' && name.length, 'invalid tool name');
  if (!tools.has(name)) tools.set(name, {
    // The host repairs nested JSON and handles missing fields as tool results.
    // Validate the object here without letting Pi coerce the provider's data.
    name, label: name, description, parameters: {type: 'object', properties: {}},
    hostSchema: schema,
    async execute(id, args) {
      const call = rawCalls.get(id);
      check(call?.name === name && object(args), 'call mismatch');
      emit('tool', v2 ? {id, name, argsHash: hash(call.raw)} : {id});
      const packet = await read('result');
      check(packet.id === id, 'result id mismatch');
      if (v2) check(typeof packet.isError === 'boolean', 'invalid result status');
      const text = textOf(packet);
      rawCalls.delete(id);
      exchanged = true;
      return {content: [{type: 'text', text}], isError: packet.isError === true, details: {}};
    },
  });
}
const context = {messages: [], tools: []};
const model = {id: 'host', api: 'host', provider: 'host'};
async function hostStream(_, request) {
  if (v2) {
    if (!turn) receipt = hash(request.messages.find(m => m.role === 'user').content);
    emit('model', {receipt});
  } else emit('model');
  const reply = await read('reply');
  const text = textOf(reply);
  const calls = reply.calls === undefined ? [] : reply.calls;
  check(Array.isArray(calls) && rawCalls.size === 0, 'invalid calls');
  const content = text ? [{type: 'text', text}] : [];
  // Validate the entire batch before any side effect, including late-bound tools.
  for (const call of calls) {
    check(object(call) && typeof call.id === 'string' && call.id.length && !rawCalls.has(call.id), 'invalid or duplicate call id');
    check(typeof call.arguments === 'string' || (!v2 && call.arguments === undefined), 'invalid arguments field');
    const raw = call.arguments ?? '{}';
    let args;
    try { args = JSON.parse(raw); } catch { throw new ProtocolError('invalid arguments'); }
    check(object(args), 'expected argument object');
    proxy(call.name);
    rawCalls.set(call.id, {name: call.name, raw});
    content.push({type: 'toolCall', id: call.id, name: call.name, arguments: args});
  }
  context.tools.splice(0, context.tools.length, ...tools.values());
  const stopReason = calls.length ? 'toolUse' : 'stop';
  const stream = createAssistantMessageEventStream();
  const zero = {input: 0, output: 0, cacheRead: 0, cacheWrite: 0};
  const message = {role: 'assistant', content, stopReason, timestamp: Date.now(),
    api: model.api, provider: model.provider, model: model.id,
    usage: {...zero, totalTokens: 0, cost: {...zero, total: 0}}};
  stream.push({type: 'done', reason: stopReason, message});
  stream.end();
  return stream;
}

async function main() {
  const start = await read('start');
  check(start.protocol === undefined || start.protocol === 2, 'unsupported protocol');
  v2 = start.protocol === 2;
  check(Array.isArray(start.tools), 'invalid tools');
  for (const tool of start.tools) {
    check(object(tool) && (tool.description === undefined || typeof tool.description === 'string') &&
      (tool.parameters === undefined || object(tool.parameters)), 'invalid tool definition');
    proxy(tool.name, tool.description, tool.parameters);
  }
  context.tools = [...tools.values()];
  const prompts = v2 ? [{role:'user', content:textOf(start), timestamp:Date.now()}] : [];
  const config = {
    model, toolExecution: 'sequential', convertToLlm: messages => messages,
    finishTurn({context, newMessages, message, toolResults}) {
      check(rawCalls.size === 0, 'unsettled calls');
      const text = message.content.filter(c => c.type === 'text').map(c => c.text).join('');
      if (v2) receipt = hash([hash(text), ...toolResults.map(r =>
        (r.isError ? '1:' : '0:') + hash(r.content[0].text))].join('|'));
      // Keep the last complete exchange in Pi. Older pairs, compaction, media
      // and queued messages are represented by Android's canonical history.
      const offset = context.messages.lastIndexOf(message);
      if (offset > 0) context.messages.splice(0, offset);
      newMessages.length = 0;
      if (toolResults.length) turn++;
    },
  };
  await runAgentLoop(prompts, context, config, async event => {
    if (event.type === 'tool_execution_start') exchanged = false;
    // A genuine host error result is recoverable. A transport failure is not.
    if (event.type === 'tool_execution_end' && !exchanged) {
      throw new ProtocolError('tool exchange failed: expected matching result');
    }
  }, undefined, hostStream);
  emit('done', v2 ? {receipt} : {});
}
try { await main(); }
catch (error) {
  emit('error', {message: error instanceof ProtocolError ? error.message : 'Pi core failed'});
  process.exitCode = 1;
} finally {
  input.close();
  process.stdin.destroy();
}
