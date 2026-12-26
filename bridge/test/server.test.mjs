import test from 'node:test';
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createServer } from 'node:http';
import { mkdtempSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { checkBindHost, createBridge, loadPresets, sanitizeForGlasses } from '../server.mjs';

const TEST_TOKEN = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef';

async function start(t, options = {}) {
  const server = createBridge({
    token: TEST_TOKEN, threadId: 'thread', dbPath: ':memory:',
    runner: async () => ({ reply: 'Done' }), ...options,
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const close = async () => {
    if (!server.listening) return;
    server.close();
    await once(server, 'close');
  };
  t.after(close);
  const call = async (path, body, auth = 'Bearer ' + TEST_TOKEN) => {
    const response = await fetch('http://127.0.0.1:' + server.address().port + path, {
      method: body === undefined ? 'GET' : 'POST',
      headers: { Authorization: auth },
      body: typeof body === 'string' || Buffer.isBuffer(body) ? body : JSON.stringify(body),
    });
    return { code: response.status, ...await response.json() };
  };
  return { call, close, ask: (requestId, text, wait = true) => call(wait ? '/ask?wait=1' : '/ask', { requestId, text }) };
}

test('health is minimal, all other routes require exact bearer, weak tokens and non-loopback hosts rejected', async t => {
  const { call } = await start(t);
  assert.deepEqual(await call('/health', undefined, ''), { code: 200, ok: true });
  for (const route of ['/ask', '/transcribe', '/latest', '/config', '/reset']) {
    const body = route === '/latest' ? undefined : {};
    assert.equal((await call(route + '?token=' + TEST_TOKEN, body, '')).code, 401);
    assert.equal((await call(route, body, 'Bearer ' + TEST_TOKEN.slice(0, -4) + 'xxxx')).code, 401);
  }
  assert.equal((await call('/config', undefined, '')).code, 401);
  assert.throws(() => createBridge({ threadId: 'th', token: '' }));
  assert.throws(() => createBridge({ threadId: 'th', token: 'too-short' }));
  assert.throws(() => createBridge({ threadId: 'th', token: 'replace-with-openssl-rand-hex-32' }));
  assert.throws(() => createBridge({ threadId: 'th', token: TEST_TOKEN, maxTurns: 0 }));
  assert.throws(() => createBridge({ threadId: 'th', token: TEST_TOKEN, maxTurns: Number.NaN }));
  assert.throws(() => checkBindHost('0.0.0.0', false));
  assert.doesNotThrow(() => checkBindHost('127.0.0.1', false));
  assert.doesNotThrow(() => checkBindHost('::1', false));
});

test('config matches T3 options array, only accepts curated tuples, and supports custom models file', async t => {
  const calls = [];
  const { call } = await start(t, { runner: async args => {
    calls.push(args);
    const [id, value] = (args[8] ?? 'thought_level=medium').split('=');
    return { instanceId: args[4] ?? 'antigravity', model: args[6] ?? 'gemini-4-neon', options: [{ id, value }] };
  } });
  const { config } = await call('/config');
  assert.deepEqual(calls[0], ['thread', 'configure', 'thread', '--json']);
  assert.equal(config.level, 'medium');
  assert.equal(config.presets.length, 4);
  for (const { provider, model, optionKey, levels } of config.presets) {
    assert.deepEqual(levels, ['low', 'medium', 'high']);
    const updated = await call('/config', { provider, model, level: 'high' });
    assert.deepEqual(calls.at(-1), ['thread', 'configure', 'thread', '--provider', provider, '--model', model, '--option', optionKey + '=high', '--json']);
    assert.equal(updated.config.level, 'high');
    assert.equal(updated.config.provider, provider);
  }
  for (const bad of [{ provider: 'codex' }, { model: '--fresh' }, { level: 'max' }]) {
    assert.equal((await call('/config', { ...config, ...bad })).code, 400);
  }
  assert.equal(calls.length, 5);

  const dir = mkdtempSync(join(tmpdir(), 'lens-models-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const goodPath = join(dir, 'models.json');
  writeFileSync(goodPath, JSON.stringify([{
    id: 'custom', label: 'Custom Model', provider: 'myProvider', model: 'my-model-1', optionKey: 'effort', levels: ['low', 'high'],
  }]));
  assert.equal(loadPresets(goodPath).length, 1);
  const badPath = join(dir, 'bad.json');
  writeFileSync(badPath, JSON.stringify([{
    id: 'bad', label: 'Bad', provider: '--inject', model: 'm', optionKey: 'k', levels: ['low'],
  }]));
  assert.throws(() => loadPresets(badPath));
});

test('FIFO, exact records, duplicate waits, conflicts, and fresh reset consumed once', async t => {
  const gate = Promise.withResolvers();
  const calls = [];
  const { ask, call } = await start(t, { clock: () => 42, runner: async (args, input) => {
    calls.push({ args, input });
    if (input === 'two') await gate.promise;
    return { code: 0, parsed: { reply: '**' + input + '** [END] \n' } };
  } });
  assert.equal((await call('/latest')).code, 404);
  assert.equal((await call('/reset', {})).code, 200);
  assert.equal((await ask('x', '')).code, 400);
  const first = await ask('1', 'one');
  assert.deepEqual(first.state, { requestId: '1', prompt: 'one', reply: '**one**', displayReply: 'one',
    status: 'done', error: null, timestampMs: 42, endSession: true });
  assert.deepEqual(calls[0].args, ['thread', 'send', 'thread', '-', '--wait', '--json', '--fresh']);
  assert.equal((await ask('2', 'two', false)).code, 202);
  assert.equal((await ask('2', 'two', false)).state.status, 'working');
  assert.equal((await ask('2', 'changed')).code, 409);
  assert.equal((await call('/reset', {})).code, 409);
  assert.equal((await ask('3', 'three', false)).code, 202);
  assert.deepEqual((await call('/latest')).state, first.state);
  assert.equal((await call('/latest?requestId=3')).state.status, 'working');
  assert.equal(calls.length, 2);
  const duplicate = ask('2', 'two');
  gate.resolve();
  assert.equal((await duplicate).state.displayReply, 'two');
  assert.equal((await ask('3', 'three')).state.displayReply, 'three');
  assert.deepEqual((await call('/latest?requestId=1')).state, first.state);
  assert.deepEqual(calls.map(c => c.input), ['one', 'two', 'three']);
  assert.deepEqual(calls[1].args, ['thread', 'send', 'thread', '-', '--wait', '--json']);
});

test('restart preserves results and pending reset, queued work resumes without repeating dispatched turns, retention prunes old rows', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'neon-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const dbPath = join(dir, 'test.sqlite');
  const a = await start(t, { dbPath, maxTurns: 2 });
  await a.ask('0', 'zero');
  await a.ask('1', 'first');
  await a.ask('1b', 'second-kept');
  assert.equal((await a.call('/latest?requestId=0')).code, 404);
  await a.call('/reset', {});
  await a.close();
  assert.equal(statSync(dbPath).mode & 0o777, 0o600);
  const b = await start(t, { dbPath, runner: async args => {
    assert.ok(args.includes('--fresh'));
    return new Promise(() => {});
  } });
  assert.equal((await b.ask('1', 'first')).state.status, 'done');
  await b.ask('2', 'second', false);
  await b.ask('3', 'third', false);
  await b.close();
  const calls = [];
  const c = await start(t, { dbPath, runner: async (_, text) => { calls.push(text); return { reply: 'ok' }; } });
  assert.equal((await c.ask('2', 'second')).state.status, 'error');
  assert.equal((await c.ask('3', 'third')).state.status, 'done');
  assert.deepEqual(calls, ['third']);
});

test('validation, approval, failure redaction, terminal marker, linear-time sanitization, and reply cap', async t => {
  const { call, ask } = await start(t, { runner: async (_, text) => {
    if (text === 'fail') throw new Error('private detail');
    if (text === 'approval') return { code: 2 };
    if (text === 'huge') return { reply: 'x'.repeat(100_000) };
    return { reply: text };
  } });
  for (const body of ['{', 'null', '[]', {}, { requestId: {}, text: 'test' }]) assert.equal((await call('/ask', body)).code, 400);
  assert.equal((await call('/ask', 'a'.repeat(70000))).code, 413);
  assert.equal((await call('/latest?requestId=unknown')).code, 404);
  const failure = await ask('f', 'fail');
  assert.equal(failure.state.status, 'error');
  assert.doesNotMatch(JSON.stringify(failure), /private/);
  assert.equal((await ask('a', 'approval')).state.status, 'approval_needed');
  assert.equal((await ask('e', '[END]')).state.displayReply, '');
  assert.equal((await ask('m', 'Not [END] yet')).state.endSession, false);
  assert.equal((await ask('h', 'huge')).state.reply.length, 32_768);
  assert.equal(sanitizeForGlasses('“**Yes**” [here](https://test/) — https://test/ …'), '"Yes" here - [link in thread] ...');
  const t0 = performance.now();
  sanitizeForGlasses('[a](x'.repeat(20_000));
  assert.ok(performance.now() - t0 < 200, 'sanitizeForGlasses must run in linear time');
});

test('optional STT forwards only WAV, no credentials or upstream errors', async t => {
  assert.equal((await (await start(t)).call('/transcribe', 'hello')).code, 503);
  const wav = Buffer.alloc(64);
  wav.write('RIFF'); wav.write('WAVE', 8);
  const upstream = createServer(async (req, res) => {
    assert.equal(req.headers.authorization, undefined);
    assert.equal(req.headers['content-type'], 'audio/wav');
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    assert.deepEqual(Buffer.concat(chunks), wav);
    res.end(JSON.stringify({ text: ' hello ' }));
  });
  upstream.listen(0, '127.0.0.1');
  await once(upstream, 'listening');
  t.after(() => upstream.close());
  const { call } = await start(t, { sttUrl: 'http://127.0.0.1:' + upstream.address().port });
  assert.equal((await call('/transcribe', 'hello')).code, 400);
  assert.equal((await call('/transcribe', wav)).text, 'hello');
});

test('ask wait hands off without cancelling or repeating the worker', async t => {
  const gate = Promise.withResolvers();
  let sends = 0;
  const { call, ask } = await start(t, { askWaitMs: 300, runner: async () => {
    sends++;
    await gate.promise;
    return { reply: 'finished' };
  } });
  const startMs = performance.now();
  const delayed = await ask('slow', 'slow question');
  assert.ok(performance.now() - startMs >= 250);
  assert.equal(delayed.code, 202);
  assert.equal(delayed.state.status, 'working');
  assert.equal((await call('/latest?requestId=slow')).state.status, 'working');
  gate.resolve();
  assert.equal((await ask('slow', 'slow question')).state.reply, 'finished');
  assert.equal(sends, 1);
});

test('production spawn sends the prompt only to stdin and handles missing binaries', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'neon-runner-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const bin = join(dir, 'test-t3');
  writeFileSync(bin, `#!/usr/bin/env node
    const args = process.argv.slice(2);
    if (args.join(' ') !== 'thread send thread - --wait --json') process.exit(1);
    let stdin = '';
    process.stdin.setEncoding('utf8');
    process.stdin.on('data', data => { stdin += data; });
    process.stdin.on('end', () => console.log(JSON.stringify({ reply: stdin })));
  `, { mode: 0o700 });
  const { ask } = await start(t, { t3Bin: bin, runner: undefined });
  const prompt = '--fresh "line one"\nline two';
  assert.equal((await ask('one', prompt)).state.reply, prompt);
  rmSync(bin);
  assert.equal((await ask('two', 'test')).state.status, 'error');
});
