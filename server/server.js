#!/usr/bin/env node
// Claude 远程桥接服务 (demo)
// 在 PC 上拉起一个 Claude Code CLI 会话（stream-json 双向流），通过 WebSocket 暴露给远程客户端（安卓 App / 浏览器）。
// 用法: node server.js [--port 8787] [--cwd <工作目录>] [--token 123456] [--model <模型>]
import http from 'node:http';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { WebSocketServer } from 'ws';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

// ---------- 参数 ----------
const argv = process.argv.slice(2);
function arg(name, def) {
  const i = argv.indexOf('--' + name);
  return i >= 0 && argv[i + 1] ? argv[i + 1] : def;
}
const PORT = Number(arg('port', process.env.PORT || 8787));
const CWD = path.resolve(arg('cwd', process.cwd()));
const TOKEN = arg('token', String(Math.floor(100000 + Math.random() * 900000)));
const MODEL = arg('model', '');
const PERMISSION_MODE = arg('permission-mode', 'default');

// ---------- 子进程环境：以 ~/.claude/settings.json 的 env 块为准（API 环境的关键） ----------
function buildChildEnv() {
  const env = { ...process.env };
  try {
    const s = JSON.parse(fs.readFileSync(path.join(os.homedir(), '.claude', 'settings.json'), 'utf8'));
    if (s && s.env && typeof s.env === 'object') Object.assign(env, s.env);
  } catch { /* 没有 settings.json 就用当前环境变量 */ }
  return env;
}

// ---------- 状态 ----------
const clients = new Set();          // 已认证的 ws 客户端
const transcript = [];              // 发给客户端的精简事件序列（用于重连回放）
const pendingPermissions = new Map(); // request_id -> { tool_name, input, description }
const pendingControl = new Map();   // request_id -> subtype（我们自己发的 control_request）
let child = null;
let childReady = false;
let busy = false;
let sessionInfo = { cwd: CWD, model: null, session_id: null, permission_mode: PERMISSION_MODE };
let stdoutBuf = '';
let seq = 0;

function log(...a) { console.log(new Date().toLocaleTimeString(), ...a); }

// ---------- 广播 ----------
function record(ev) {
  ev.seq = ++seq;
  if (ev.type === 'delta' && transcript.length) {
    const last = transcript[transcript.length - 1];
    if (last.type === 'delta' && last.kind === ev.kind) { last.text += ev.text; last.seq = ev.seq; return ev; }
  }
  transcript.push(ev);
  if (transcript.length > 500) transcript.splice(0, transcript.length - 500);
  return ev;
}
function broadcast(ev, { store = true } = {}) {
  if (store) record(ev);
  const s = JSON.stringify(ev);
  for (const c of clients) { try { c.send(s); } catch {} }
}

// ---------- Claude 子进程 ----------
function claudeArgs() {
  const args = [
    '-p',
    '--input-format', 'stream-json',
    '--output-format', 'stream-json',
    '--verbose',
    '--include-partial-messages',
    '--permission-prompt-tool=stdio',
    '--permission-mode', PERMISSION_MODE,
  ];
  if (MODEL) args.push('--model', MODEL);
  return args;
}

function spawnChild() {
  if (child) return;
  stdoutBuf = '';
  childReady = false;
  log('启动 claude 子进程, cwd =', CWD);
  // shell:true 是为了在 Windows 上找到 npm 的 claude.cmd；参数全是常量，无注入风险
  child = spawn('claude', claudeArgs(), {
    cwd: CWD,
    env: buildChildEnv(),
    shell: true,
    stdio: ['pipe', 'pipe', 'pipe'],
    windowsHide: true,
  });
  broadcast({ type: 'status', state: 'starting' });

  child.stdout.setEncoding('utf8');
  child.stdout.on('data', (chunk) => {
    stdoutBuf += chunk;
    let i;
    while ((i = stdoutBuf.indexOf('\n')) >= 0) {
      const line = stdoutBuf.slice(0, i).trim();
      stdoutBuf = stdoutBuf.slice(i + 1);
      if (!line) continue;
      let msg; try { msg = JSON.parse(line); } catch { continue; }
      try { onCliMessage(msg); } catch (e) { log('处理 CLI 消息出错:', e.message); }
    }
  });
  child.stderr.setEncoding('utf8');
  child.stderr.on('data', (d) => {
    const t = String(d).trim();
    if (t) log('[claude stderr]', t.slice(0, 300));
  });
  child.on('exit', (code, signal) => {
    log('claude 子进程退出', code, signal || '');
    child = null; childReady = false;
    // 子进程退出时，等待中的审批全部作废
    for (const id of pendingPermissions.keys()) broadcast({ type: 'permission_resolved', request_id: id, allow: false, expired: true });
    pendingPermissions.clear();
    busy = false;
    broadcast({ type: 'status', state: 'exited', code });
  });
  child.on('error', (e) => {
    log('启动 claude 失败:', e.message);
    broadcast({ type: 'notice', text: '启动 claude 失败: ' + e.message });
  });
}

function killChild() {
  if (!child) return;
  const c = child;
  child = null;
  try { c.stdin.end(); } catch {}
  try { c.kill(); } catch {}
}

function writeCli(obj) {
  if (!child) return false;
  try { child.stdin.write(JSON.stringify(obj) + '\n'); return true; } catch { return false; }
}

// ---------- CLI -> 客户端 ----------
function shortPath(p) {
  try { const rel = path.relative(CWD, p); return rel && !rel.startsWith('..') ? rel : p; } catch { return p; }
}
function summarizeInput(name, input) {
  if (!input || typeof input !== 'object') return '';
  if (input.file_path) return shortPath(String(input.file_path)).slice(0, 160);
  const pick = input.path || input.command || input.pattern || input.url || input.description || input.prompt;
  if (pick) return String(pick).slice(0, 160);
  try { return JSON.stringify(input).slice(0, 160); } catch { return ''; }
}

function flattenToolResult(content) {
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) {
    return content.map((c) => (c && typeof c === 'object' ? (c.text || c.content || '') : String(c))).join('\n');
  }
  return '';
}

function onCliMessage(m) {
  switch (m.type) {
    case 'system': {
      if (m.subtype === 'init') {
        childReady = true;
        sessionInfo = { cwd: m.cwd || CWD, model: m.model || null, session_id: m.session_id || null, permission_mode: m.permissionMode || PERMISSION_MODE };
        broadcast({ type: 'session', ...sessionInfo });
        broadcast({ type: 'status', state: busy ? 'busy' : 'ready' });
      } else if (m.subtype === 'permission_denied') {
        broadcast({ type: 'notice', text: m.message || '权限被拒绝' });
      }
      break;
    }
    case 'stream_event': {
      const ev = m.event || {};
      if (ev.type === 'content_block_delta' && ev.delta) {
        if (ev.delta.type === 'text_delta' && ev.delta.text) broadcast({ type: 'delta', kind: 'text', text: ev.delta.text });
        else if (ev.delta.type === 'thinking_delta' && ev.delta.thinking) broadcast({ type: 'delta', kind: 'thinking', text: ev.delta.thinking });
      }
      break;
    }
    case 'assistant': {
      const content = (m.message && m.message.content) || [];
      for (const block of content) {
        if (block && block.type === 'tool_use') {
          broadcast({ type: 'tool_use', id: block.id, name: block.name, summary: summarizeInput(block.name, block.input) });
        }
      }
      break;
    }
    case 'user': {
      const content = (m.message && m.message.content) || [];
      if (Array.isArray(content)) {
        for (const block of content) {
          if (block && block.type === 'tool_result') {
            const text = flattenToolResult(block.content);
            broadcast({ type: 'tool_result', tool_use_id: block.tool_use_id, is_error: !!block.is_error, preview: text.slice(0, 500), truncated: text.length > 500 });
          }
        }
      }
      break;
    }
    case 'control_request': {
      const req = m.request || {};
      if (req.subtype === 'can_use_tool') {
        pendingPermissions.set(m.request_id, { tool_name: req.tool_name, input: req.input || {}, description: req.description || '' });
        broadcast({ type: 'permission_request', request_id: m.request_id, tool_name: req.tool_name, description: req.description || '', summary: summarizeInput(req.tool_name, req.input) });
      } else {
        log('未处理的 control_request:', req.subtype);
        // 拒绝未知的交互请求，避免会话卡住
        writeCli({ type: 'control_response', response: { subtype: 'error', request_id: m.request_id, error: 'unsupported in demo' } });
        broadcast({ type: 'notice', text: `暂不支持的交互请求: ${req.subtype}` });
      }
      break;
    }
    case 'control_response': {
      const id = m.response && m.response.request_id;
      if (id && pendingControl.has(id)) {
        const subtype = pendingControl.get(id);
        pendingControl.delete(id);
        if (subtype === 'set_permission_mode' && m.response.subtype === 'success') {
          const mode = (m.response.response && m.response.response.mode) || '';
          sessionInfo.permission_mode = mode;
          broadcast({ type: 'notice', text: `权限模式已切换为: ${mode}` });
        }
      }
      break;
    }
    case 'result': {
      busy = false;
      broadcast({
        type: 'turn_end',
        is_error: !!m.is_error,
        subtype: m.subtype || '',
        result: typeof m.result === 'string' ? m.result.slice(0, 4000) : '',
        cost_usd: typeof m.total_cost_usd === 'number' ? m.total_cost_usd : null,
        duration_ms: typeof m.duration_ms === 'number' ? m.duration_ms : null,
        num_turns: typeof m.num_turns === 'number' ? m.num_turns : null,
      });
      broadcast({ type: 'status', state: 'ready' });
      break;
    }
    default:
      break; // hook_started / thinking_tokens 等噪声事件不转发
  }
}

// ---------- 客户端 -> CLI ----------
function handleClientMessage(ws, msg) {
  if (!msg || typeof msg !== 'object') return;
  switch (msg.type) {
    case 'user_message': {
      const text = typeof msg.text === 'string' ? msg.text.trim() : '';
      if (!text) return;
      if (!child) spawnChild();
      busy = true;
      broadcast({ type: 'user', text });
      const ok = writeCli({ type: 'user', message: { role: 'user', content: [{ type: 'text', text }] } });
      if (!ok) broadcast({ type: 'notice', text: '发送失败：Claude 进程未就绪' });
      broadcast({ type: 'status', state: 'busy' });
      break;
    }
    case 'permission_response': {
      const id = msg.request_id;
      const pending = pendingPermissions.get(id);
      if (!pending) return;
      pendingPermissions.delete(id);
      const allow = !!msg.allow;
      const response = allow
        ? { behavior: 'allow', updatedInput: pending.input }
        : { behavior: 'deny', message: typeof msg.message === 'string' && msg.message ? msg.message : '用户在远程端拒绝了此操作' };
      writeCli({ type: 'control_response', response: { subtype: 'success', request_id: id, response } });
      broadcast({ type: 'permission_resolved', request_id: id, allow });
      break;
    }
    case 'interrupt': {
      if (!child) return;
      const request_id = 'int-' + crypto.randomUUID();
      pendingControl.set(request_id, 'interrupt');
      writeCli({ type: 'control_request', request_id, request: { subtype: 'interrupt' } });
      broadcast({ type: 'notice', text: '已发送中断请求' });
      break;
    }
    case 'set_permission_mode': {
      if (!child || typeof msg.mode !== 'string') return;
      const request_id = 'mode-' + crypto.randomUUID();
      pendingControl.set(request_id, 'set_permission_mode');
      writeCli({ type: 'control_request', request_id, request: { subtype: 'set_permission_mode', mode: msg.mode } });
      break;
    }
    case 'new_session': {
      killChild();
      transcript.length = 0;
      pendingPermissions.clear();
      busy = false;
      seq = 0;
      spawnChild();
      broadcast({ type: 'notice', text: '已开始新会话' }, { store: false });
      break;
    }
    case 'ping':
      try { ws.send(JSON.stringify({ type: 'pong' })); } catch {}
      break;
  }
}

// ---------- HTTP + WebSocket ----------
const PUBLIC_DIR = path.join(__dirname, 'public');
const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://x');
  if (url.pathname === '/health') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ ok: true, busy, hasChild: !!child, clients: clients.size, cwd: CWD }));
    return;
  }
  if (url.pathname === '/' || url.pathname === '/index.html') {
    try {
      const html = fs.readFileSync(path.join(PUBLIC_DIR, 'index.html'));
      res.writeHead(200, { 'content-type': 'text/html; charset=utf-8' });
      res.end(html);
      return;
    } catch {}
  }
  res.writeHead(404); res.end('not found');
});

const wss = new WebSocketServer({ server, path: '/ws' });
server.on('upgrade', (req, socket, head) => { log('ws upgrade 请求:', req.url, 'from', req.socket.remoteAddress); socket.on('error', (e) => log('upgrade socket error:', e.message)); });
wss.on('error', (e) => log('wss error:', e.message));

wss.on('connection', (ws, req) => {
  log('ws 连接建立, from', req.socket.remoteAddress);
  ws.on('error', (e) => log('ws client error:', e.message));
  let authed = false;
  const authTimer = setTimeout(() => { if (!authed) ws.close(4001, 'auth timeout'); }, 10000);

  ws.on('message', (data) => {
    let msg; try { msg = JSON.parse(data.toString()); } catch { return; }
    if (!authed) {
      if (msg.type === 'auth' && String(msg.token) === TOKEN) {
        authed = true; clearTimeout(authTimer); clients.add(ws);
        log('客户端已认证, 当前在线', clients.size);
        ws.send(JSON.stringify({ type: 'hello', cwd: sessionInfo.cwd, model: sessionInfo.model, busy, permission_mode: sessionInfo.permission_mode, pending: [...pendingPermissions.entries()].map(([request_id, p]) => ({ type: 'permission_request', request_id, tool_name: p.tool_name, description: p.description, summary: summarizeInput(p.tool_name, p.input) })) }));
        ws.send(JSON.stringify({ type: 'history', items: transcript }));
      } else {
        ws.send(JSON.stringify({ type: 'auth_failed' }));
        ws.close(4003, 'bad token');
      }
      return;
    }
    try { handleClientMessage(ws, msg); } catch (e) { log('处理客户端消息出错:', e.message); }
  });
  ws.on('close', () => { clearTimeout(authTimer); clients.delete(ws); });
  ws.on('error', () => { clearTimeout(authTimer); clients.delete(ws); });
});

function lanAddresses() {
  const out = [];
  for (const list of Object.values(os.networkInterfaces())) {
    for (const ni of list || []) {
      if (ni.family === 'IPv4' && !ni.internal) out.push(ni.address);
    }
  }
  return out;
}

server.listen(PORT, '0.0.0.0', () => {
  const ips = lanAddresses();
  console.log('==============================================');
  console.log(' Claude 远程桥接服务已启动 (demo)');
  console.log(' 工作目录 :', CWD);
  console.log(' 访问令牌 :', TOKEN, '  (手机端/浏览器里填这个)');
  console.log(' 本机地址 : ws://127.0.0.1:' + PORT + '/ws');
  for (const ip of ips) console.log(' 局域网   : ws://' + ip + ':' + PORT + '/ws');
  console.log(' 浏览器测试: http://127.0.0.1:' + PORT + '/');
  console.log('==============================================');
  spawnChild();
});

function shutdown() { killChild(); try { wss.close(); server.close(); } catch {} process.exit(0); }
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
