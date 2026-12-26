// Node 24, no third-party dependencies. Keep the SQLite directory private.
import { spawn } from 'node:child_process';
import { timingSafeEqual } from 'node:crypto';
import { chmodSync, mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { fileURLToPath } from 'node:url';

const DEFAULT_PRESETS = [
  ['neon', 'Gemini Neon', 'antigravity', 'gemini-4-neon', 'thought_level'],
  ['astra', 'GPT-6.3 Astra', 'codex', 'gpt-6.3-astra', 'reasoningEffort'],
  ['opus', 'Claude Opus 5.6', 'claudeAgent', 'claude-opus-5-6', 'effort'],
  ['fable', 'Claude Fable 5.2', 'claudeAgent', 'claude-fable-5-2', 'effort'],
].map(([id, label, provider, model, optionKey]) =>
  ({ id, label, provider, model, optionKey, levels: ['low', 'medium', 'high'] }));

const SAFE_TOKEN = /^[a-zA-Z0-9._:/-]{1,80}$/;
export function loadPresets(filePath) {
  if (!filePath) return DEFAULT_PRESETS;
  const parsed = JSON.parse(readFileSync(filePath, 'utf8'));
  if (!Array.isArray(parsed) || !parsed.length) throw new Error('Models file must be a non-empty JSON array');
  return parsed.map((p, i) => {
    const { id, label, provider, model, optionKey, levels } = p ?? {};
    if (typeof id !== 'string' || typeof label !== 'string' ||
        typeof provider !== 'string' || !SAFE_TOKEN.test(provider) || provider.startsWith('-') ||
        typeof model !== 'string' || !SAFE_TOKEN.test(model) || model.startsWith('-') ||
        typeof optionKey !== 'string' || !SAFE_TOKEN.test(optionKey) || optionKey.startsWith('-') ||
        !Array.isArray(levels) || !levels.length ||
        !levels.every(l => typeof l === 'string' && SAFE_TOKEN.test(l) && !l.startsWith('-'))) {
      throw new Error(`Invalid model preset at index ${i}`);
    }
    return { id, label, provider, model, optionKey, levels: [...levels] };
  });
}

function stripMarkdownLinks(text) {
  let out = '';
  let i = 0;
  let noMoreCloseBracket = false;
  let noMoreCloseParen = false;
  while (i < text.length) {
    if (!noMoreCloseBracket && !noMoreCloseParen && text[i] === '[') {
      const closeBracket = text.indexOf(']', i + 1);
      if (closeBracket === -1) {
        noMoreCloseBracket = true;
      } else if (closeBracket > i + 1 && text[closeBracket + 1] === '(') {
        const nextOpen = text.indexOf('[', i + 1);
        if (nextOpen === -1 || nextOpen > closeBracket) {
          const closeParen = text.indexOf(')', closeBracket + 2);
          if (closeParen === -1) {
            noMoreCloseParen = true;
          } else if (closeParen > closeBracket + 2) {
            out += text.slice(i + 1, closeBracket);
            i = closeParen + 1;
            continue;
          }
        }
      }
    }
    out += text[i++];
  }
  return out;
}

const MAX_REPLY_CHARS = 32_768;

export function sanitizeForGlasses(raw) {
  const bounded = raw.length > MAX_REPLY_CHARS ? raw.slice(0, MAX_REPLY_CHARS) : raw;
  return stripMarkdownLinks(bounded.replace(/```[\s\S]*?(?:```|$)/g, ' [code in thread] '))
    .replace(/https?:\/\/\S+/gi, '[link in thread]')
    .replace(/[`*_~#>]/g, '')
    .replace(/[‘’]/g, "'").replace(/[“”]/g, '"').replace(/[–—]/g, '-').replace(/…/g, '...')
    .replace(/[^\x20-\x7E\n]/g, ' ').replace(/ +/g, ' ').replace(/\n+/g, '\n')
    .trim().slice(0, 1024);
}

const PLACEHOLDER_TOKEN = /replace[-_ ]?with|changeme|your[-_ ]?token|example/i;
const LOOPBACK_HOSTS = new Set(['127.0.0.1', '::1', 'localhost']);

export function validateToken(token) {
  if (typeof token !== 'string') throw new Error('Token required');
  const trimmed = token.trim();
  if (trimmed.length < 32) throw new Error('Token must be at least 32 characters (use openssl rand -hex 32)');
  if (PLACEHOLDER_TOKEN.test(trimmed)) throw new Error('Placeholder token rejected; generate a random token');
  return trimmed;
}

export function checkBindHost(host, allowInsecure = false) {
  if (LOOPBACK_HOSTS.has(host)) return;
  if (!allowInsecure) {
    throw new Error(`Refusing to bind plain HTTP bridge to non-loopback HOST="${host}" (set RAYNEO_ALLOW_INSECURE_HOST=1 to override)`);
  }
  process.stderr.write(`WARNING: Binding plain HTTP bridge with bearer auth to non-loopback host "${host}".\n`);
}

function runT3(bin, args, stdin, signal) {
  return new Promise((resolve, reject) => {
    const env = { ...process.env };
    delete env.RAYNEO_BRIDGE_TOKEN;
    const child = spawn(bin, args, {
      stdio: ['pipe', 'pipe', 'ignore'], signal, killSignal: 'SIGKILL', env,
    });
    // Node's spawn timeout can keep the event loop alive after ENOENT.
    const timeout = setTimeout(() => child.kill('SIGKILL'), 600_000).unref();
    const chunks = [];
    let size = 0;
    child.stdout.on('data', chunk => {
      size += chunk.length;
      if (size > 4 * 1024 * 1024) child.kill('SIGKILL');
      else chunks.push(chunk);
    });
    child.on('error', reject);
    child.stdin.on('error', () => {}); // A failed spawn or early exit can close stdin first.
    child.stdin.end(stdin);
    child.on('close', code => {
      clearTimeout(timeout);
      if (code !== 0) return resolve({ code });
      try {
        const raw = Buffer.concat(chunks).toString('utf8').trim();
        let parsed;
        try { parsed = JSON.parse(raw); }
        catch { parsed = JSON.parse(raw.split('\n').at(-1)); }
        resolve({ code, parsed });
      } catch (err) { reject(err); }
    });
  });
}

class HttpError extends Error {
  constructor(status, message) { super(message); this.status = status; }
}

async function readBytes(req, limit) {
  const chunks = [];
  let size = 0;
  for await (const chunk of req.iterator({ destroyOnReturn: false })) {
    size += chunk.length;
    if (size > limit) {
      req.resume();
      throw new HttpError(413, 'Body too large');
    }
    chunks.push(chunk);
  }
  return Buffer.concat(chunks);
}

async function readJson(req) {
  const bytes = await readBytes(req, 64 * 1024);
  let value;
  try { value = JSON.parse(bytes.toString('utf8')); } catch {}
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new HttpError(400, 'Invalid JSON object');
  return value;
}

function send(res, status, data) {
  res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
  res.end(JSON.stringify(data));
}

function exchange(row) {
  if (!row) throw new HttpError(404, 'No such exchange');
  const { requestId, prompt, status, reply, displayReply, endSession, error, timestampMs } = row;
  return { requestId, prompt, status, reply, displayReply, endSession: Boolean(endSession), error, timestampMs };
}

function openStore(path) {
  if (path !== ':memory:') mkdirSync(dirname(path), { recursive: true, mode: 0o700 });
  const db = new DatabaseSync(path);
  if (path !== ':memory:') chmodSync(path, 0o600);
  db.exec(`
    PRAGMA busy_timeout=3000;
    PRAGMA journal_mode=WAL;
    CREATE TABLE IF NOT EXISTS turns (
      id INTEGER PRIMARY KEY, requestId TEXT UNIQUE NOT NULL, prompt TEXT NOT NULL,
      status TEXT NOT NULL DEFAULT 'working', started INTEGER NOT NULL DEFAULT 0,
      fresh INTEGER NOT NULL, reply TEXT NOT NULL DEFAULT '', displayReply TEXT NOT NULL DEFAULT '',
      endSession INTEGER NOT NULL DEFAULT 0, error TEXT, timestampMs INTEGER NOT NULL
    );
    CREATE INDEX IF NOT EXISTS pending ON turns(status, id);
    CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value INTEGER NOT NULL);
    INSERT OR IGNORE INTO settings VALUES ('fresh', 0);
  `);
  return db;
}

export function createBridge({
  threadId, token, t3Bin = 't3', sttUrl, dbPath = fileURLToPath(new URL('./.data/bridge.sqlite', import.meta.url)),
  presets = DEFAULT_PRESETS, runner, clock = Date.now, askWaitMs = 35_000, maxTurns = 500,
} = {}) {
  if (!threadId || threadId.startsWith('-')) throw new Error('Thread ID required');
  if (!Number.isInteger(maxTurns) || maxTurns < 1) throw new Error('maxTurns must be a positive integer');
  if (!Number.isInteger(askWaitMs) || askWaitMs < 1) throw new Error('askWaitMs must be a positive integer');
  const validToken = validateToken(token);
  const auth = Buffer.from('Bearer ' + validToken);
  const db = openStore(dbPath);
  const abort = new AbortController();
  const find = db.prepare('SELECT * FROM turns WHERE requestId=?');
  const nextQueued = db.prepare("SELECT * FROM turns WHERE status='working' AND started=0 ORDER BY id LIMIT 1");
  const anyWorking = db.prepare("SELECT 1 FROM turns WHERE status='working' LIMIT 1");
  const latest = db.prepare("SELECT * FROM turns WHERE status!='working' ORDER BY id DESC LIMIT 1");
  const insert = db.prepare(`INSERT INTO turns(requestId,prompt,timestampMs,fresh)
    VALUES (?,?,?,(SELECT value FROM settings WHERE key='fresh'))`);
  const setFresh = db.prepare("UPDATE settings SET value=? WHERE key='fresh'");
  const start = db.prepare('UPDATE turns SET started=1 WHERE id=?');
  const finish = db.prepare(`UPDATE turns SET status=?,reply=?,displayReply=?,endSession=?,error=?,timestampMs=? WHERE id=?`);
  const prune = db.prepare(`DELETE FROM turns WHERE status!='working' AND id NOT IN (
    SELECT id FROM turns WHERE status!='working' ORDER BY id DESC LIMIT ?
  )`);
  const waiters = new Map();
  let busy = false;

  async function invoke(args, stdin = '') {
    const result = runner ? await runner(args, stdin) : await runT3(t3Bin, args, stdin, abort.signal);
    if (result?.code === 2) return { approval: true };
    const data = result?.parsed ?? result;
    if ((result?.code !== undefined && result.code !== 0) || !data || data.error) throw new Error('T3 failed');
    return data;
  }

  async function runTurn(row) {
    const args = ['thread', 'send', threadId, '-', '--wait', '--json'];
    if (row.fresh) args.push('--fresh');
    try {
      const data = await invoke(args, row.prompt);
      if (data.approval || data.status === 'approval_needed') {
        return ['approval_needed', 'Approval or input needed. Review in T3.', 0, null];
      }
      if (typeof data.reply !== 'string') throw new Error('Missing reply');
      const end = /\[END\]\s*$/i.test(data.reply);
      const rawReply = data.reply.replace(/\[END\]\s*$/i, '').trim();
      const reply = rawReply.length > MAX_REPLY_CHARS ? rawReply.slice(0, MAX_REPLY_CHARS) : rawReply;
      return ['done', reply || (end ? '' : 'Done.'), Number(end), null];
    } catch {
      return ['error', 'T3 request failed.', 0, 'T3 request failed.'];
    }
  }

  async function work() {
    if (busy || abort.signal.aborted) return;
    busy = true;
    try {
      for (let row; (row = nextQueued.get());) {
        start.run(row.id);
        const [status, reply, end, error] = await runTurn(row);
        if (abort.signal.aborted) return;
        const display = sanitizeForGlasses(reply) || (reply ? 'See thread.' : '');
        finish.run(status, reply, display, end, error, clock(), row.id);
        if (maxTurns > 0) prune.run(maxTurns);
        for (const resolve of waiters.get(row.requestId) ?? []) resolve();
      }
    } finally { busy = false; }
  }

  function triggerWork() { work().catch(() => {}); }

  function wait(id, res) {
    return new Promise(resolve => {
      const subscribers = waiters.get(id) ?? new Set();
      waiters.set(id, subscribers);
      const timeout = setTimeout(done, askWaitMs);
      function done() {
        clearTimeout(timeout);
        res.off('close', done);
        subscribers.delete(done);
        if (!subscribers.size) waiters.delete(id);
        resolve();
      }
      subscribers.add(done);
      res.once('close', done);
    });
  }

  async function config(update) {
    const args = ['thread', 'configure', threadId];
    if (update) {
      const { provider, model, level } = update;
      const preset = presets.find(p => p.provider === provider && p.model === model);
      if (!preset?.levels.includes(level)) throw new HttpError(400, 'Unsupported model or level');
      args.push('--provider', provider, '--model', model, '--option', preset.optionKey + '=' + level);
    }
    try {
      const data = await invoke([...args, '--json']);
      const provider = data.instanceId ?? data.provider;
      const model = data.model;
      if (!provider || !model) throw new Error('Missing configuration');
      const key = presets.find(p => p.provider === provider && p.model === model)?.optionKey;
      const level = Array.isArray(data.options) ? data.options.find(o => o.id === key)?.value : data.options?.[key];
      return { provider, model, level: level ?? data.level ?? '', presets };
    } catch { throw new HttpError(502, 'T3 configuration unavailable'); }
  }

  const server = createServer({ requestTimeout: Math.max(50_000, askWaitMs + 15_000), headersTimeout: 10_000 }, async (req, res) => {
    try {
      const url = new URL(req.url, 'http://localhost');
      const route = req.method + ' ' + url.pathname;
      if (route === 'GET /health') return send(res, 200, { ok: true });
      const header = Buffer.from(req.headers.authorization ?? '');
      if (auth.length !== header.length || !timingSafeEqual(header, auth)) throw new HttpError(401, 'Unauthorized');
      if (route === 'GET /config' || route === 'POST /config') {
        return send(res, 200, { ok: true, config: await config(req.method === 'POST' ? await readJson(req) : null) });
      }
      if (route === 'GET /latest') {
        const id = url.searchParams.get('requestId');
        return send(res, 200, { ok: true, state: exchange(id === null ? latest.get() : find.get(id)) });
      }
      if (route === 'POST /reset') {
        if (anyWorking.get()) throw new HttpError(409, 'Turn in progress');
        setFresh.run(1);
        return send(res, 200, { ok: true });
      }
      if (route === 'POST /ask') {
        const { requestId, text } = await readJson(req);
        if (typeof requestId !== 'string' || !/^[a-zA-Z0-9._:-]{1,128}$/.test(requestId) ||
            typeof text !== 'string' || !text.trim() || text.includes('\0') || text.length > 8192) {
          throw new HttpError(400, 'Invalid requestId or text');
        }
        const previous = find.get(requestId);
        if (previous && previous.prompt !== text) throw new HttpError(409, 'Request ID already used');
        if (!previous) {
          db.exec('BEGIN IMMEDIATE');
          try {
            insert.run(requestId, text, clock());
            setFresh.run(0);
            db.exec('COMMIT');
          } catch (err) { db.exec('ROLLBACK'); throw err; }
          triggerWork();
        }
        if (url.searchParams.get('wait') === '1' && (!previous || previous.status === 'working')) {
          await wait(requestId, res);
        }
        if (res.destroyed) return;
        const state = exchange(find.get(requestId));
        return send(res, state.status === 'working' ? 202 : 200, { ok: true, state });
      }
      if (route === 'POST /transcribe') {
        if (!sttUrl) throw new HttpError(503, 'Transcription unavailable');
        const bytes = await readBytes(req, 512 * 1024);
        if (bytes.length < 44 || bytes.toString('ascii', 0, 4) !== 'RIFF' || bytes.toString('ascii', 8, 12) !== 'WAVE') {
          throw new HttpError(400, 'Expected WAV audio');
        }
        try {
          const result = await fetch(sttUrl, {
            method: 'POST', body: bytes, headers: { 'Content-Type': 'audio/wav' },
            redirect: 'error', signal: AbortSignal.timeout(15_000),
          });
          if (!result.ok) throw new Error();
          const { text } = await result.json();
          if (typeof text !== 'string') throw new Error();
          return send(res, 200, { ok: true, text: text.trim() });
        } catch { throw new HttpError(502, 'Transcription failed'); }
      }
      throw new HttpError(404, 'Not found');
    } catch (err) {
      if (!res.destroyed) send(res, err.status ?? 500, { ok: false, error: err instanceof HttpError ? err.message : 'Internal error' });
    }
  });
  server.once('listening', () => {
    // Recover only after binding the port. A second launch must not disturb a live worker.
    // A dispatched turn may already have reached T3, so it must never be sent twice.
    db.exec(`UPDATE turns SET status='error', reply='Interrupted. Check T3.', displayReply='Interrupted. Check T3.',
      error='Interrupted. Check T3.' WHERE status='working' AND started=1`);
    triggerWork();
  });
  server.once('close', () => { abort.abort(); db.close(); });
  return server;
}

if (import.meta.main) {
  const { RAYNEO_THREAD_ID: threadId, RAYNEO_BRIDGE_TOKEN: token, T3_BIN: t3Bin,
    RAYNEO_STT_URL: sttUrl, RAYNEO_DB_PATH: dbPath, RAYNEO_MODELS_FILE: modelsFile,
    RAYNEO_ASK_WAIT_MS: rawAskWait, RAYNEO_MAX_TURNS: rawMaxTurns,
    RAYNEO_ALLOW_INSECURE_HOST: allowInsecure,
    HOST = '127.0.0.1', PORT = '8790' } = process.env;
  process.umask(0o077);
  checkBindHost(HOST, allowInsecure === '1');
  const presets = loadPresets(modelsFile);
  const askWaitMs = rawAskWait ? Number(rawAskWait) : 35_000;
  const maxTurns = rawMaxTurns ? Number(rawMaxTurns) : 500;
  createBridge({ threadId, token, t3Bin, sttUrl, dbPath, presets, askWaitMs, maxTurns }).listen(Number(PORT), HOST);
}
