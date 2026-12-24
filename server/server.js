#!/usr/bin/env node
// Claude 远程桥接服务（Windows / Linux 均可运行）
// 把本机的 Claude 会话通过 WebSocket 暴露给手机 App / 浏览器：
//   - 会话列表：运行中的会话（桌面端/终端）+ 历史会话（可直接续接控制）+ 本服务拉起的新会话
//   - 运行中的会话：真同步模式——跟随转录文件看输出，并通过会话的消息管道（cc-msg）把手机消息注入原会话
//     （管道不可用时退化为只读镜像；“续接副本”用 --resume --fork-session 派生副本）
//   - 已关闭的历史会话：直接 --resume 续接，支持发送消息、权限审批、问答、计划批准、中断、切换审批模式
// 用法: node server.js [--port 8787] [--token 123456] [--cwd <新会话默认目录>] [--model <模型>] [--permission-mode default] [--session <会话ID>] [--claude <claude可执行文件>]
import http from 'node:http';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import net from 'node:net';
import crypto from 'node:crypto';
import { spawn, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { WebSocketServer } from 'ws';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const IS_WIN = process.platform === 'win32';

// ---------- 参数 ----------
const argv = process.argv.slice(2);
function arg(name, def) {
  const i = argv.indexOf('--' + name);
  return i >= 0 && argv[i + 1] ? argv[i + 1] : def;
}
const PORT = Number(arg('port', process.env.PORT || 8787));
const CWD_ARG = arg('cwd', '');
let CWD = path.resolve(CWD_ARG || process.cwd()); // 新会话默认目录
const TOKEN = arg('token', String(Math.floor(100000 + Math.random() * 900000)));
const MODEL = arg('model', '');
const NEW_SESSION_MODEL = MODEL || 'claude-fable-5[1m]'; // 与桌面端新建会话时使用的模型一致
const PERMISSION_MODE = arg('permission-mode', 'default');
const PERMISSION_MODES = ['default', 'auto', 'acceptEdits', 'plan', 'dontAsk', 'bypassPermissions']; // 与桌面端模式列表一致
const SESSION_ARG = arg('session', ''); // 启动后自动附着的会话 ID（可选）
const CLAUDE_BIN = resolveClaudeBin(arg('claude', process.env.CLAUDE_BIN || 'claude')); // claude 可执行文件（Linux 上不在 PATH 时用 --claude 指定）

/** 解析 claude 可执行文件：显式给了路径就直接用；否则依次在 PATH 和常见安装位置（~/.local/bin、/usr/local/bin 等）里找。 */
function resolveClaudeBin(bin) {
  if (path.isAbsolute(bin) || bin.includes('/') || bin.includes('\\')) return bin;
  if (IS_WIN) return bin; // Windows 下 spawn 走 shell，'claude' 由 shell 从 PATH 解析（claude.cmd）
  const dirs = String(process.env.PATH || '').split(path.delimiter).filter(Boolean);
  dirs.push(path.join(os.homedir(), '.local', 'bin'), '/usr/local/bin', '/usr/bin', path.join(os.homedir(), '.npm-global', 'bin'));
  for (const d of dirs) {
    const p = path.join(d, bin);
    try { fs.accessSync(p, fs.constants.X_OK); return p; } catch {}
  }
  return bin; // 交给 spawn 去报错
}

// ---------- 子进程环境：以 ~/.claude/settings.json 的 env 块为准（API 环境的关键） ----------
function buildChildEnv() {
  const env = { ...process.env };
  try {
    const s = JSON.parse(fs.readFileSync(path.join(os.homedir(), '.claude', 'settings.json'), 'utf8'));
    if (s && s.env && typeof s.env === 'object') Object.assign(env, s.env);
  } catch { /* 没有 settings.json 就用当前环境变量 */ }
  return env;
}

// ---------- 全局状态 ----------
const clients = new Set();          // 已认证的 ws 客户端
let transcript = [];                // 发给客户端的精简事件序列（用于回放）
let seq = 0;
let attachMode = 'none';            // 'none' | 'mirror'（只读镜像）| 'live'（真同步：镜像 + 消息管道注入原会话）| 'child'（本服务自己的 CLI 子进程，可写）
let sessionInfo = { session_id: null, cwd: CWD, model: null, name: '', permission_mode: '' };
let busy = false;
const pendingPermissions = new Map(); // request_id -> { tool_name, input, description, suggestions }
const pendingControl = new Map();     // request_id -> { subtype, mode? }

// 子进程（attachMode === 'child'）
let child = null;
let childRoot = null;               // 子进程运行在哪个根：Windows 本机（winRoot）或某个 WSL 发行版
let childReady = false;
let stdoutBuf = '';
let spawnSeq = 0;                   // 每次启动/杀死子进程递增，用来忽略旧进程的迟到事件

// 镜像（attachMode === 'mirror'）
let mirror = null;                  // { sessionId, pid, file, offset, pending, lastStatus, timer, regTimer }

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
function sendTo(ws, ev) { try { ws.send(JSON.stringify(ev)); } catch {} }

// =====================================================================
// 会话发现：桌面端实时注册表 + 历史转录文件
// =====================================================================
function sanitizeProjectDir(cwd) { return String(cwd).replace(/[^A-Za-z0-9]/g, '-'); }
function isAlive(pid) { try { process.kill(pid, 0); return true; } catch { return false; } }

// ---------- 数据根目录：Windows 本机 + 运行中的 WSL 发行版（Debian 等） ----------
// 每个 root：{ id, kind:'win'|'wsl', distro, user, uncBase, home, linuxHome, claude }
// WSL 的文件通过 \\wsl.localhost\<发行版>\... 访问；进程存活看 <uncBase>/proc/<pid>。
let wslRootsCache = { at: 0, roots: [] };
function wslRoots() {
  if (!IS_WIN) return [];
  const now = Date.now();
  if (now - wslRootsCache.at < 10000) return wslRootsCache.roots;
  const roots = [];
  try {
    const r = spawnSync('wsl.exe', ['-l', '--running', '-q'], { timeout: 4000, windowsHide: true });
    const out = r && r.stdout ? r.stdout.toString('utf16le').replace(/\u0000/g, '') : '';
    for (const distro of out.split(/\r?\n/).map((s) => s.trim()).filter(Boolean)) {
      if (/^docker-desktop/i.test(distro)) continue;
      const uncBase = '//wsl.localhost/' + distro;
      let users = [];
      try { users = fs.readdirSync(uncBase + '/home'); } catch { continue; }
      const candidates = users.map((u) => ({ user: u, linuxHome: '/home/' + u })).concat([{ user: 'root', linuxHome: '/root' }]);
      for (const c of candidates) {
        const home = uncBase + c.linuxHome;
        try { if (!fs.statSync(home + '/.claude').isDirectory()) continue; } catch { continue; }
        roots.push({ id: 'wsl:' + distro + ':' + c.user, kind: 'wsl', distro, user: c.user, uncBase, home, linuxHome: c.linuxHome, claude: home + '/.claude' });
      }
    }
  } catch { /* 没有 WSL 或 wsl.exe 不可用 */ }
  wslRootsCache = { at: now, roots };
  return roots;
}
function winRoot() { return { id: 'win', kind: 'win', home: os.homedir(), claude: path.join(os.homedir(), '.claude') }; }
function allRoots() { return [winRoot(), ...wslRoots()]; }
function isAliveIn(root, pid) {
  if (!root || root.kind === 'win') return isAlive(pid);
  try { return fs.existsSync(root.uncBase + '/proc/' + pid); } catch { return false; }
}
function cwdExistsIn(root, cwd) {
  try {
    if (!root || root.kind === 'win') return fs.statSync(cwd).isDirectory();
    if (typeof cwd !== 'string' || !cwd.startsWith('/')) return false;
    return fs.statSync(root.uncBase + cwd).isDirectory();
  } catch { return false; }
}
function rootOfFile(file) {
  for (const r of allRoots()) if (file && file.startsWith(r.claude)) return r;
  return winRoot();
}

/** Claude 桌面端把每个交互式会话登记在 ~/.claude/sessions/<pid>.json（进程退出后文件会被清理）。 */
function listLiveSessions() {
  const out = [];
  for (const root of allRoots()) {
    const dir = root.claude + '/sessions';
    let files = [];
    try { files = fs.readdirSync(dir).filter((f) => /^\d+\.json$/.test(f)); } catch { continue; }
    let alivePids = null;
    if (root.kind === 'wsl') {
      try { alivePids = new Set(fs.readdirSync(root.uncBase + '/proc').filter((x) => /^\d+$/.test(x))); } catch { continue; }
    }
    for (const f of files) {
      const pid = Number(f.slice(0, -5));
      if (alivePids ? !alivePids.has(String(pid)) : !isAlive(pid)) continue;
      try {
        const j = JSON.parse(fs.readFileSync(dir + '/' + f, 'utf8'));
        if (!j || typeof j.pid !== 'number' || typeof j.sessionId !== 'string') continue;
        if (!j.cwd) continue;
        j._root = root;
        out.push(j);
      } catch { /* 半写入的文件，下次再读 */ }
    }
  }
  return out;
}

function findTranscriptInRoot(root, sessionId, cwd) {
  const base = root.claude + '/projects';
  if (cwd) {
    const direct = base + '/' + sanitizeProjectDir(cwd) + '/' + sessionId + '.jsonl';
    if (fs.existsSync(direct)) return direct;
  }
  try {
    for (const d of fs.readdirSync(base)) {
      const p = base + '/' + d + '/' + sessionId + '.jsonl';
      if (fs.existsSync(p)) return p;
    }
  } catch { /* project dir 不存在 */ }
  return null;
}
function findTranscript(sessionId, cwd) {
  // 同一个会话可能同时在本机（桌面端 SSH/远程连接留下的 ssh-<id> 存根）和 WSL 里各有一份转录：
  // 优先选「该根目录能访问 cwd」的那份，否则续接时会拿本机存根里的 Linux 路径去本机找目录而报错
  let fallback = null;
  for (const root of allRoots()) {
    const p = findTranscriptInRoot(root, sessionId, cwd);
    if (!p) continue;
    if (!cwd || cwdExistsIn(root, cwd)) return p;
    if (!fallback) fallback = p;
  }
  return fallback;
}

function stripSystemReminders(s) {
  return String(s).replace(/<system-reminder>[\s\S]*?<\/system-reminder>/g, '').trim();
}

function readRange(fd, start, len) {
  const buf = Buffer.alloc(len);
  const n = fs.readSync(fd, buf, 0, len, start);
  return buf.toString('utf8', 0, n);
}

/** 从转录文件提取元信息：cwd、标题（custom-title 或首条用户消息）、最后使用的模型。只读首尾各一段，避免加载大文件。 */
function extractHistoryMeta(file, size) {
  const fd = fs.openSync(file, 'r');
  let head = '', tail = '';
  try {
    if (size <= 160000) { head = readRange(fd, 0, size); tail = head; }
    else { head = readRange(fd, 0, 80000); tail = readRange(fd, size - 80000, 80000); }
  } finally { fs.closeSync(fd); }
  let cwd = null, name = '', model = null, firstPrompt = '';
  for (const l of head.split('\n')) {
    if (!l.trim()) continue;
    let j; try { j = JSON.parse(l); } catch { continue; }
    if (!cwd && typeof j.cwd === 'string') cwd = j.cwd;
    if (j.type === 'custom-title' && j.customTitle) name = j.customTitle;
    if (!firstPrompt && j.type === 'user' && !j.isMeta) {
      const c = j.message && j.message.content;
      let t = '';
      if (typeof c === 'string') t = c;
      else if (Array.isArray(c)) { const b = c.find((x) => x && x.type === 'text'); if (b) t = b.text || ''; }
      t = stripSystemReminders(t);
      if (t) firstPrompt = t.replace(/\s+/g, ' ').slice(0, 60);
    }
  }
  for (const l of tail.split('\n')) { // 尾部覆盖更新的标题 / 模型
    if (!l.trim()) continue;
    let j; try { j = JSON.parse(l); } catch { continue; }
    if (j.type === 'custom-title' && j.customTitle) name = j.customTitle;
    if (j.type === 'assistant' && j.message && typeof j.message.model === 'string' && j.message.model !== '<synthetic>') model = j.message.model;
  }
  return { cwd, name, model, firstPrompt };
}

const historyCache = new Map(); // file -> { mtime, size, meta }
let historyListCache = { at: 0, limit: 0, list: null };
const UUID_FILE_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.jsonl$/i;

/** 扫描各根目录 ~/.claude/projects 下的转录文件（不含子代理 sidechain），按修改时间取最近的若干条。 */
function listHistorySessions(limit = 80) {
  if (historyListCache.list && historyListCache.limit === limit && Date.now() - historyListCache.at < 4000) return historyListCache.list;
  const files = [];
  for (const root of allRoots()) {
    const base = root.claude + '/projects';
    let dirs = [];
    try { dirs = fs.readdirSync(base); } catch { continue; }
    // WSL 里旧会话的转录很多（几百个）：每个根目录只取最近修改的一批，免得每次都 stat 上百个文件
    const inRoot = [];
    for (const d of dirs) {
      let names; try { names = fs.readdirSync(base + '/' + d); } catch { continue; }
      for (const f of names) {
        if (!UUID_FILE_RE.test(f)) continue;
        const p = base + '/' + d + '/' + f;
        let st; try { st = fs.statSync(p); } catch { continue; }
        inRoot.push({ p, sid: f.slice(0, 36), mtime: st.mtimeMs, size: st.size, root });
      }
    }
    inRoot.sort((a, b) => b.mtime - a.mtime);
    for (const f of inRoot.slice(0, root.kind === 'win' ? limit : 60)) files.push(f);
  }
  files.sort((a, b) => b.mtime - a.mtime);
  const out = [];
  for (const f of files) {
    if (out.length >= limit) break;
    const hit = historyCache.get(f.p);
    let meta;
    if (hit && hit.mtime === f.mtime && hit.size === f.size) meta = hit.meta;
    else {
      try { meta = extractHistoryMeta(f.p, f.size); } catch { continue; }
      historyCache.set(f.p, { mtime: f.mtime, size: f.size, meta });
    }
    if (!meta.cwd) continue;
    if (!cwdExistsIn(f.root, meta.cwd)) continue;
    out.push({
      session_id: f.sid, name: meta.name || meta.firstPrompt || '', cwd: meta.cwd,
      owner: 'history', live: false, status: '', updated_at: Math.round(f.mtime), model: meta.model || null,
      env: f.root.kind === 'wsl' ? ('WSL · ' + f.root.distro) : '',
    });
  }
  historyListCache = { at: Date.now(), limit, list: out };
  return out;
}

/** 合并三类会话：桌面端运行中（Windows + WSL）、本服务正在控制的、历史会话。 */
function buildSessions() {
  const out = new Map();
  for (const s of listLiveSessions()) {
    const isWsl = s._root && s._root.kind === 'wsl';
    out.set(s.sessionId, {
      session_id: s.sessionId, name: s.name || '', cwd: s.cwd,
      owner: String(s.entrypoint || '').startsWith('claude-desktop') ? 'desktop' : 'terminal',
      live: true, status: s.status === 'busy' ? 'busy' : 'idle',
      updated_at: s.updatedAt || s.startedAt || 0,
      env: isWsl ? ('WSL · ' + s._root.distro) : '',
    });
  }
  if (attachMode !== 'none' && sessionInfo.session_id) {
    out.set(sessionInfo.session_id, {
      session_id: sessionInfo.session_id, name: sessionInfo.name || '', cwd: sessionInfo.cwd,
      owner: 'remote', live: true, status: busy ? 'busy' : 'idle', updated_at: Date.now(),
      env: sessionInfo.env || '',
    });
  }
  for (const h of listHistorySessions()) if (!out.has(h.session_id)) out.set(h.session_id, h);
  const list = [...out.values()];
  list.sort((a, b) => (Number(b.live) - Number(a.live)) || (b.updated_at - a.updated_at));
  return list.map(({ model, ...rest }) => rest);
}

function sessionsPayload() {
  return { type: 'sessions', items: buildSessions(), active: attachMode !== 'none' ? sessionInfo.session_id : null };
}

// =====================================================================
// 桌面端转录 → 事件流（镜像模式与历史回放共用）
// =====================================================================
function shortPath(p) {
  try { const base = sessionInfo.cwd || CWD; const rel = path.relative(base, p); return rel && !rel.startsWith('..') ? rel : p; } catch { return p; }
}
function summarizeInput(name, input) {
  if (!input || typeof input !== 'object') return '';
  if (input.file_path) return shortPath(String(input.file_path)).slice(0, 160);
  if (name === 'AskUserQuestion' && Array.isArray(input.questions)) return `向你提问（${input.questions.length} 个问题）`;
  if (name === 'ExitPlanMode') return '计划等待批准';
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

function emitSessionEvent() {
  broadcast({ type: 'session', session_id: sessionInfo.session_id, cwd: sessionInfo.cwd, model: sessionInfo.model, name: sessionInfo.name, permission_mode: sessionInfo.permission_mode, env: sessionInfo.env || '', readonly: attachMode === 'mirror', live: attachMode === 'live' });
}

/** 把桌面端转录的一行转换成手机端事件（可能 0 个或多个）。 */
function convertDesktopLine(j) {
  const out = [];
  if (!j || typeof j !== 'object' || j.isSidechain) return out;
  switch (j.type) {
    case 'user': {
      // 桌面端转录里，用户发起的行会带 permissionMode（如 auto/default/plan），据此跟踪原会话的权限模式
      if (typeof j.permissionMode === 'string' && j.permissionMode && j.permissionMode !== sessionInfo.permission_mode) {
        sessionInfo.permission_mode = j.permissionMode;
        out.push({ type: 'session', session_id: sessionInfo.session_id, cwd: sessionInfo.cwd, model: sessionInfo.model, name: sessionInfo.name, permission_mode: sessionInfo.permission_mode, env: sessionInfo.env || '' });
      }
      if (j.isMeta || j.isCompactSummary || j.isVisibleInTranscriptOnly) break; // 压缩摘要/仅转录可见的提示不当作用户消息
      const c = j.message && j.message.content;
      const origin = (j.origin && j.origin.kind) || '';
      const humanOrigin = origin === 'human' || origin === '';
      if (typeof c === 'string') {
        if (humanOrigin) { const t = stripSystemReminders(c); if (t) out.push({ type: 'user', text: t }); }
        break;
      }
      if (Array.isArray(c)) {
        let humanText = '';
        for (const b of c) {
          if (!b || typeof b !== 'object') continue;
          if (b.type === 'tool_result') {
            // 手机端请求切换权限模式：桌面端会话里的 Claude 调用 set_session_permission_mode 工具，结果行告诉我们是否成功
            if (mirror && mirror.modeSwitches && mirror.modeSwitches.has(b.tool_use_id)) {
              const mm = mirror.modeSwitches.get(b.tool_use_id);
              mirror.modeSwitches.delete(b.tool_use_id);
              if (!b.is_error) {
                sessionInfo.permission_mode = mm;
                out.push({ type: 'session', session_id: sessionInfo.session_id, cwd: sessionInfo.cwd, model: sessionInfo.model, name: sessionInfo.name, permission_mode: mm, env: sessionInfo.env || '' });
                out.push({ type: 'notice', text: `权限模式已切换为: ${mm}` });
              } else {
                const em = flattenToolResult(b.content).replace(/\s+/g, ' ').slice(0, 200);
                out.push({ type: 'notice', text: `桌面端未切换权限模式${em ? '：' + em : ''}` });
              }
            }
            const text = flattenToolResult(b.content);
            out.push({ type: 'tool_result', tool_use_id: b.tool_use_id, is_error: !!b.is_error, preview: text.slice(0, 500), truncated: text.length > 500 });
          } else if (b.type === 'text' && humanOrigin) {
            humanText += stripSystemReminders(b.text || '');
          }
        }
        if (humanText.trim()) out.push({ type: 'user', text: humanText.trim() });
      }
      break;
    }
    case 'assistant': {
      const m = j.message || {};
      const c = m.content;
      if (Array.isArray(c)) {
        for (const b of c) {
          if (!b || typeof b !== 'object') continue;
          if (b.type === 'thinking' && b.thinking) out.push({ type: 'delta', kind: 'thinking', text: String(b.thinking) });
          else if (b.type === 'text' && b.text) out.push({ type: 'delta', kind: 'text', text: String(b.text) });
          else if (b.type === 'tool_use') {
            if (mirror && mirror.modeSwitches && b.name === 'mcp__ccd_session_mgmt__set_session_permission_mode' && b.input && typeof b.input === 'object') {
              const mm = b.input.mode || b.input.permission_mode;
              if (typeof mm === 'string' && mm) mirror.modeSwitches.set(b.id, mm);
            }
            out.push({ type: 'tool_use', id: b.id, name: b.name, summary: summarizeInput(b.name, b.input) });
          }
        }
      }
      if (m.stop_reason === 'end_turn') out.push({ type: 'turn_end', is_error: false, cost_usd: null, duration_ms: null });
      if (m.model && m.model !== '<synthetic>' && m.model !== sessionInfo.model) {
        sessionInfo.model = m.model;
        out.push({ type: 'session', session_id: sessionInfo.session_id, cwd: sessionInfo.cwd, model: m.model, name: sessionInfo.name, permission_mode: sessionInfo.permission_mode, env: sessionInfo.env || '' });
      }
      break;
    }
    case 'attachment': {
      // 通过 cc-msg 管道注入到运行中会话的消息（真同步）不会产生 user 行，而是记成一条
      // attachment: { type:'queued_command', prompt, origin:{ kind:'peer' } }。这里把它还原成用户气泡；
      // 人类在桌面端的输入（kind:'human'）另有正常的 user 行，任务通知（kind:'task-notification'）不显示。
      const a = j.attachment;
      if (a && a.type === 'queued_command' && typeof a.prompt === 'string' && a.prompt.trim()) {
        const kind = (a.origin && a.origin.kind) || '';
        if (kind === 'peer' || kind === 'remote' || kind === 'cross-session') {
          out.push({ type: 'user', text: a.prompt.trim(), peer: true });
        }
      }
      break;
    }
    case 'custom-title': {
      if (j.customTitle && j.customTitle !== sessionInfo.name) {
        sessionInfo.name = j.customTitle;
        out.push({ type: 'session', session_id: sessionInfo.session_id, cwd: sessionInfo.cwd, model: sessionInfo.model, name: sessionInfo.name, permission_mode: sessionInfo.permission_mode, env: sessionInfo.env || '' });
      }
      break;
    }
    default:
      break; // queue-operation / api-request-* / file-history-* / last-prompt 等不是对话内容
  }
  return out;
}

/** 把转录文件整段回放进 transcript（供 attach 后作为 history 下发给客户端）。 */
function loadHistoryFromTranscript(file) {
  let txt;
  try { txt = fs.readFileSync(file, 'utf8'); } catch { return; }
  for (const line of txt.split('\n')) {
    const l = line.trim();
    if (!l) continue;
    let j; try { j = JSON.parse(l); } catch { continue; }
    for (const ev of convertDesktopLine(j)) record(ev);
  }
}

// =====================================================================
// 镜像模式：跟随桌面端正在运行的会话（只读）
// =====================================================================
function applyDesktopStatus(s) {
  if (!mirror) return;
  let changed = false;
  const state = s.status === 'busy' ? 'busy' : 'ready';
  if (state !== mirror.lastStatus) {
    mirror.lastStatus = state;
    busy = state === 'busy';
    broadcast({ type: 'status', state });
    changed = true;
  }
  if (s.name && s.name !== sessionInfo.name) {
    sessionInfo.name = s.name;
    emitSessionEvent();
    changed = true;
  }
  if (changed) broadcast(sessionsPayload(), { store: false });
}

function readNewTranscript(silent = false) {
  if (!mirror) return;
  let st; try { st = fs.statSync(mirror.file); } catch { return; }
  if (st.size < mirror.offset) { mirror.offset = 0; mirror.pending = ''; } // 文件被替换/清空
  if (st.size === mirror.offset) return;
  const len = st.size - mirror.offset;
  const buf = Buffer.alloc(len);
  const fd = fs.openSync(mirror.file, 'r');
  try { fs.readSync(fd, buf, 0, len, mirror.offset); } finally { fs.closeSync(fd); }
  mirror.offset = st.size;
  mirror.pending += buf.toString('utf8');
  let i;
  while ((i = mirror.pending.indexOf('\n')) >= 0) {
    const line = mirror.pending.slice(0, i).trim();
    mirror.pending = mirror.pending.slice(i + 1);
    if (!line) continue;
    let j; try { j = JSON.parse(line); } catch { continue; }
    for (const ev of convertDesktopLine(j)) {
      if (silent) record(ev); else broadcast(ev);
    }
  }
}

function pollRegistry() {
  if (!mirror) return;
  const root = mirror.root || winRoot();
  const f = root.claude + '/sessions/' + mirror.pid + '.json';
  let s; try { s = JSON.parse(fs.readFileSync(f, 'utf8')); } catch { s = null; }
  if (!s || s.sessionId !== mirror.sessionId || !isAliveIn(root, mirror.pid)) { stopMirror('桌面端会话已结束'); return; }
  applyDesktopStatus(s);
}

function stopMirror(reason) {
  if (!mirror) return;
  releaseHookPendings('会话已结束');
  clearInterval(mirror.timer); clearInterval(mirror.regTimer);
  mirror = null;
  attachMode = 'none';
  busy = false;
  broadcast({ type: 'status', state: 'exited' });
  if (reason) broadcast({ type: 'notice', text: reason });
  broadcast(sessionsPayload(), { store: false });
}

// ---------- 真同步：会话消息管道（cc-msg） ----------
// Claude Code 的交互式会话会在本地监听一个消息管道（Windows 是 \\.\pipe\LOCAL\cc-msg-<hex> 命名管道，
// Linux/macOS 是 Unix socket 文件），路径登记在 ~/.claude/sessions/<pid>.json 的 messagingSocketPath。
// 连接后第一行必须是 {"type":"auth","token":...}，之后可发 {"type":"user","message":{...}} 把消息注入正在运行的会话。
// 令牌在该 pid 的伴生文件 ~/.claude/sessions/<pid>.<hex>.key 里，由本服务在运行时读取、只留在内存、不下发给客户端。
function findSessionKey(root, pid, socketPath) {
  const dir = (root || winRoot()).claude + '/sessions';
  let files = [];
  try { files = fs.readdirSync(dir).filter((f) => f.startsWith(String(pid) + '.') && f.endsWith('.key')); } catch { return null; }
  if (!files.length) return null;
  const base = String(socketPath || '').split(/[\\/]/).pop() || '';
  const ordered = files.sort((a, b) => (b.includes(base) ? 1 : 0) - (a.includes(base) ? 1 : 0));
  for (const f of ordered) {
    let raw;
    try { raw = fs.readFileSync(dir + '/' + f, 'utf8').trim(); } catch { continue; }
    if (!raw) continue;
    let token = '';
    try {
      const j = JSON.parse(raw);
      if (typeof j === 'string') token = j;
      else if (j && typeof j === 'object') {
        for (const k of ['peerToken', 'token', 'messagingToken', 'secret', 'key']) if (typeof j[k] === 'string' && j[k]) { token = j[k]; break; }
        if (!token) for (const v of Object.values(j)) if (typeof v === 'string' && v.length >= 16) { token = v; break; }
      }
    } catch {
      token = raw.split(/\s+/)[0] || '';
    }
    if (token) return token;
  }
  return null;
}

// ---------- WSL 内的子进程启动器 ----------
// wsl.exe 直接起的 Linux 进程只带 WSL 自己的默认环境，拿不到 ~/.claude/settings.json 的 env 块（API 令牌/网关/模型映射），
// 直接用会 401。这里写一个常驻 /tmp 的 node 启动器：读取 WSL 家目录 settings.json 的 env 合并进环境，再 spawn 真正的 claude，stdio 直通。
// 桌面端在 WSL 里跑的会话实际用的是 Windows 桌面端的 API 环境（镜像网络下 WSL 可直连 Windows 的本地网关），
// 所以启动器会探测 Windows settings.json 的网关是否可达：可达就用它覆盖（与桌面端一致），不可达则保留 WSL 自己的 env。
// 令牌只在 WSL 进程内存里，不出现在命令行；Windows 宿主注入的 CLAUDE_CODE_* 等变量若经 WSLENV 透传进来会被清掉，免得串到 WSL 会话。
const WSL_LAUNCHER_PATH = '/tmp/claude-remote-wsl-launch.mjs';
function winSettingsInWsl() {
  const m = /^([A-Za-z]):\\(.*)$/.exec(os.homedir());
  return m ? '/mnt/' + m[1].toLowerCase() + '/' + m[2].replace(/\\/g, '/') + '/.claude/settings.json' : '';
}
const WSL_LAUNCHER_SRC = `import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import net from 'node:net';
import { spawn } from 'node:child_process';
const WIN_SETTINGS = ${JSON.stringify(winSettingsInWsl())};
const env = { ...process.env };
for (const k of Object.keys(env)) {
  if (k === 'CLAUDECODE' || k === 'CLAUDE_PID' || k === 'CLAUDE_EFFORT' || /^CLAUDE_CODE_/.test(k)) delete env[k];
}
function readEnv(file) {
  try {
    const s = JSON.parse(fs.readFileSync(file, 'utf8'));
    return (s && s.env && typeof s.env === 'object') ? s.env : null;
  } catch { return null; }
}
function applyEnv(e) { if (e) for (const [k, v] of Object.entries(e)) if (typeof v === 'string') env[k] = v; }
applyEnv(readEnv(path.join(os.homedir(), '.claude', 'settings.json')));
function probe(urlStr) {
  return new Promise((resolve) => {
    let u; try { u = new URL(urlStr); } catch { resolve(false); return; }
    const sock = net.connect({ host: u.hostname, port: Number(u.port) || (u.protocol === 'https:' ? 443 : 80) });
    let done = false;
    const fin = (ok) => { if (!done) { done = true; try { sock.destroy(); } catch {} resolve(ok); } };
    sock.setTimeout(800, () => fin(false));
    sock.on('connect', () => fin(true));
    sock.on('error', () => fin(false));
  });
}
const winEnv = WIN_SETTINGS ? readEnv(WIN_SETTINGS) : null;
let settingsFile = '';
if (winEnv && winEnv.ANTHROPIC_BASE_URL && await probe(winEnv.ANTHROPIC_BASE_URL)) {
  applyEnv(winEnv);
  // CLI 启动时会用自己读到的 ~/.claude/settings.json 的 env 覆盖进程环境（WSL 那份指向已过期的 OpenCode 网关），
  // 所以再用 --settings 文件把桌面端的 env 叠到用户设置之上（文件 600 权限，不经过命令行参数）。
  try {
    settingsFile = '/tmp/claude-remote-wsl-settings.json';
    fs.writeFileSync(settingsFile, JSON.stringify({ env: winEnv }), { mode: 0o600 });
    try { fs.chmodSync(settingsFile, 0o600); } catch {}
  } catch { settingsFile = ''; }
}
const [bin, ...args] = process.argv.slice(2);
if (!bin) { console.error('missing binary'); process.exit(2); }
const finalArgs = settingsFile ? ['--settings', settingsFile, ...args] : args;
const c = spawn(bin, finalArgs, { stdio: 'inherit', env });
c.on('error', (e) => { console.error('spawn failed:', e.message); process.exit(127); });
c.on('exit', (code, sig) => process.exit(code == null ? (sig ? 1 : 0) : code));
for (const sig of ['SIGTERM', 'SIGINT', 'SIGHUP']) process.on(sig, () => { try { c.kill(sig); } catch {} });
`;
function ensureWslLauncher(root) {
  const f = root.uncBase + WSL_LAUNCHER_PATH;
  try {
    let cur = null; try { cur = fs.readFileSync(f, 'utf8'); } catch {}
    if (cur !== WSL_LAUNCHER_SRC) fs.writeFileSync(f, WSL_LAUNCHER_SRC);
    return true;
  } catch (e) { log('写入 WSL 启动器失败:', e.message); return false; }
}

// ---------- WSL 内的管道中继 ----------
// Windows 上的 Node 不能直接连 WSL 里的 Unix socket，所以把一小段中继脚本写进 WSL 的 /tmp，
// 用 `wsl.exe -d <发行版> -u <用户> -- node /tmp/...` 运行它：stdin 收 JSON（socketPath/token/frames），
// 连上会话管道发帧后把结果 JSON 打到 stdout。令牌只经本机 stdin 传递，不出现在命令行里。
const WSL_RELAY_PATH = '/tmp/claude-remote-wsl-relay.mjs';
const WSL_RELAY_SRC = `import net from 'node:net';
let raw = '';
process.stdin.setEncoding('utf8');
process.stdin.on('data', (d) => { raw += d; });
process.stdin.on('end', () => {
  let req; try { req = JSON.parse(raw); } catch { console.log(JSON.stringify({ ok: false, error: 'bad request' })); return; }
  let settled = false;
  const done = (r) => { if (!settled) { settled = true; console.log(JSON.stringify(r)); process.exit(0); } };
  let sock;
  try { sock = net.connect(req.socketPath); } catch (e) { done({ ok: false, error: e.message }); return; }
  let resp = '';
  const timer = setTimeout(() => { try { sock.destroy(); } catch {} done({ ok: false, error: '连接管道超时' }); }, 4000);
  sock.on('connect', () => {
    try {
      sock.write(JSON.stringify({ type: 'auth', token: req.token }) + '\\n');
      for (const f of req.frames || []) sock.write(JSON.stringify(f) + '\\n');
      sock.end();
    } catch (e) { clearTimeout(timer); done({ ok: false, error: e.message }); return; }
    setTimeout(() => { clearTimeout(timer); done({ ok: true }); }, 350);
  });
  sock.on('data', (d) => { resp += d.toString(); });
  sock.on('error', (e) => { clearTimeout(timer); done({ ok: false, error: e.message }); });
  sock.on('close', () => {
    clearTimeout(timer);
    const errLine = resp.split('\\n').find((l) => /"error"|"type":"error"|unauthorized|invalid/i.test(l));
    done(errLine ? { ok: false, error: errLine.slice(0, 200) } : { ok: true });
  });
});`;
function ensureWslRelay(root) {
  const f = root.uncBase + WSL_RELAY_PATH;
  try {
    if (!fs.existsSync(f) || fs.statSync(f).size !== Buffer.byteLength(WSL_RELAY_SRC)) fs.writeFileSync(f, WSL_RELAY_SRC);
    return true;
  } catch (e) { log('写入 WSL 中继脚本失败:', e.message); return false; }
}
function wslPipeInject(m, frames) {
  return new Promise((resolve) => {
    let settled = false;
    const done = (r) => { if (!settled) { settled = true; resolve(r); } };
    const root = m.root;
    if (!ensureWslRelay(root)) { done({ ok: false, error: '无法在 WSL 中写入中继脚本' }); return; }
    let c;
    try {
      c = spawn('wsl.exe', ['-d', root.distro, '-u', root.user, '--', 'node', WSL_RELAY_PATH], { stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
    } catch (e) { done({ ok: false, error: e.message }); return; }
    let out = '', err = '';
    const timer = setTimeout(() => { try { c.kill(); } catch {} done({ ok: false, error: 'WSL 管道连接超时' }); }, 9000);
    c.stdout.setEncoding('utf8'); c.stderr.setEncoding('utf8');
    c.stdout.on('data', (d) => { out += d; });
    c.stderr.on('data', (d) => { err += d; });
    c.on('error', (e) => { clearTimeout(timer); done({ ok: false, error: e.message }); });
    c.on('close', () => {
      clearTimeout(timer);
      const line = out.trim().split('\n').filter(Boolean).pop() || '';
      try { const j = JSON.parse(line); done({ ok: !!j.ok, error: j.error }); }
      catch { done({ ok: false, error: (err || out || 'WSL 中继无输出').trim().replace(/\s+/g, ' ').slice(0, 200) }); }
    });
    try { c.stdin.write(JSON.stringify({ socketPath: m.socketPath, token: m.token, frames })); c.stdin.end(); }
    catch (e) { clearTimeout(timer); done({ ok: false, error: e.message }); }
  });
}

/**
 * 通过 cc-msg 管道注入一条 user 消息。返回 Promise<{ok, error?}>。
 * opts.priority === 'now' 时 CLI 会立即中断正在生成的回合（消息随后作为 peer 消息送达并开启新回合）。
 * 目标是 WSL 里的会话时走 wsl.exe 中继（Windows 不能直接连 Linux 的 Unix socket）。
 */
function pipeInject(m, text, opts = {}) {
  if (m.root && m.root.kind === 'wsl') {
    const frame = { type: 'user', message: { role: 'user', content: text } };
    if (opts.priority) frame.priority = opts.priority;
    return wslPipeInject(m, [frame]);
  }
  return new Promise((resolve) => {
    let settled = false;
    const done = (r) => { if (!settled) { settled = true; resolve(r); } };
    let sock;
    try { sock = net.connect(m.socketPath); } catch (e) { done({ ok: false, error: e.message }); return; }
    let resp = '';
    const timer = setTimeout(() => { try { sock.destroy(); } catch {} done({ ok: false, error: '连接管道超时' }); }, 4000);
    sock.on('connect', () => {
      try {
        sock.write(JSON.stringify({ type: 'auth', token: m.token }) + '\n');
        const frame = { type: 'user', message: { role: 'user', content: text } };
        if (opts.priority) frame.priority = opts.priority;
        sock.write(JSON.stringify(frame) + '\n');
        sock.end();
      } catch (e) { clearTimeout(timer); done({ ok: false, error: e.message }); return; }
      setTimeout(() => { clearTimeout(timer); done({ ok: true }); }, 350);
    });
    sock.on('data', (d) => { resp += d.toString(); });
    sock.on('error', (e) => { clearTimeout(timer); done({ ok: false, error: e.message }); });
    sock.on('close', () => {
      clearTimeout(timer);
      const errLine = resp.split('\n').find((l) => /"error"|"type":"error"|unauthorized|invalid/i.test(l));
      if (errLine) done({ ok: false, error: errLine.slice(0, 200) }); else done({ ok: true });
    });
  });
}

// ---------- 真同步：桌面端审批转发（Claude Code 的 PermissionRequest hook） ----------
// 安装器把下面的 HTTP hook 写进用户设置 ~/.claude/settings.json（必须是“设置里的 hook”——
// 插件/技能自带的 hook 在 auto 模式下不被信任，设置里的 hook 才能回答桌面端弹出的审批）：
//   {"matcher":"","hooks":[{"type":"http","url":"http://127.0.0.1:<port>/hook/permission","timeout":600}]}
// 桌面端会话每次要弹审批（工具授权 / AskUserQuestion 提问 / ExitPlanMode 计划确认）时，
// CLI 会先 POST 到这里；本服务把它转成手机上的审批卡片，等手机回答后把 hook 决策 JSON 作为响应回给 CLI。
// 不接管的情况（手机没连、不是当前真同步的那个会话、超时）一律回 {}（“不做决策”），CLI 照常弹桌面端原生审批框。
const HOOK_WAIT_MS = Number(arg('hook-wait', process.env.CLAUDE_REMOTE_HOOK_WAIT || 300000));
const REMOTE_STOP_TEXT = '（来自手机端的停止指令：用户已按下“停止”。请立即停止当前任务，不要再调用任何工具、不要继续之前的工作，只回复一句“已停止”，然后等待用户的下一条指令。）';
const HOOK_URL_RE = /^http:\/\/127\.0\.0\.1:\d+\/hook\/permission\/?$/;
let hookHits = 0; // 收到的 PermissionRequest hook 请求数（/health 里可见，用于确认 hook 是否生效）

/** 该根目录的用户设置里是否已经装了我们的 PermissionRequest hook（只看配置，不代表当前会话是否已加载）。 */
function hookInstalled(root) {
  try {
    const f = ((root && root.claude) || winRoot().claude) + '/settings.json';
    const s = JSON.parse(fs.readFileSync(f, 'utf8'));
    const arr = (s && s.hooks && Array.isArray(s.hooks.PermissionRequest)) ? s.hooks.PermissionRequest : [];
    for (const m of arr) for (const h of ((m && m.hooks) || [])) if (h && h.type === 'http' && HOOK_URL_RE.test(String(h.url || ''))) return true;
  } catch { /* 没有 settings.json 或解析失败都按未安装处理 */ }
  return false;
}

function sendJson(res, code, obj) {
  try { res.writeHead(code, { 'content-type': 'application/json' }); res.end(JSON.stringify(obj)); } catch {}
}

function readHttpBody(req, limit = 2 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    let size = 0; const chunks = [];
    req.on('data', (c) => { size += c.length; if (size > limit) { reject(new Error('body too large')); try { req.destroy(); } catch {} return; } chunks.push(c); });
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

/** 把手机端的 permission_response 转成 PermissionRequest hook 的决策对象（decision）。 */
function buildHookDecision(pending, msg, allow) {
  if (!allow) {
    const d = { behavior: 'deny', message: (typeof msg.message === 'string' && msg.message) ? msg.message : '用户在远程端拒绝了此操作' };
    if (msg.interrupt) d.interrupt = true;
    return d;
  }
  const d = { behavior: 'allow' };
  if (pending.tool_name === 'AskUserQuestion' && msg.answers && typeof msg.answers === 'object') {
    d.updatedInput = { ...pending.input, answers: msg.answers };
  } else if (msg.updated_input && typeof msg.updated_input === 'object') {
    d.updatedInput = msg.updated_input;
  }
  const perms = [];
  if (msg.use_suggestions && pending.suggestions && pending.suggestions.length) perms.push(...pending.suggestions);
  if (pending.tool_name === 'ExitPlanMode' && !perms.some((x) => x && x.type === 'setMode')) perms.push({ type: 'setMode', mode: 'acceptEdits', destination: 'session' });
  if (perms.length) d.updatedPermissions = perms;
  return d;
}

/** 处理 Claude Code 的 HTTP hook 请求（仅本机回环地址）。 */
async function handleHookHttp(req, res) {
  const remote = req.socket.remoteAddress || '';
  const loop = remote === '127.0.0.1' || remote === '::1' || remote === '::ffff:127.0.0.1';
  if (!loop) { sendJson(res, 403, {}); return; }
  if (req.method !== 'POST') { sendJson(res, 405, {}); return; }
  // “不做决策” = 200 + {}：CLI 继续走原生审批流程（桌面端弹窗）
  const noDecision = () => { try { res.writeHead(200, { 'content-type': 'application/json' }); res.end('{}'); } catch {} };
  let raw; try { raw = await readHttpBody(req); } catch { sendJson(res, 400, {}); return; }
  let body; try { body = JSON.parse(raw); } catch { noDecision(); return; }
  if (!body || body.hook_event_name !== 'PermissionRequest') { noDecision(); return; }
  hookHits++;
  const hookSid = String(body.session_id || '');
  // 只接管「手机正在真同步的那个原会话」；子进程 / 其它桌面会话 / 没有手机在线时都不干预
  const ours = attachMode === 'live' && mirror && mirror.token && hookSid === mirror.sessionId;
  if (!ours || clients.size === 0) {
    if (ours) log('hook 审批到达但手机未连接，交还桌面端:', body.tool_name);
    noDecision(); return;
  }

  const tool_name = String(body.tool_name || '');
  const input = (body.tool_input && typeof body.tool_input === 'object') ? body.tool_input : {};
  const suggestions = Array.isArray(body.permission_suggestions) ? body.permission_suggestions : [];
  if (typeof body.permission_mode === 'string' && body.permission_mode && body.permission_mode !== sessionInfo.permission_mode) {
    sessionInfo.permission_mode = body.permission_mode;
    emitSessionEvent();
  }
  const request_id = 'hook-' + crypto.randomUUID();
  let done = false;
  let timer = null;
  const entry = {
    tool_name, input, description: '', suggestions, source: 'hook',
    // decision 为 null → 不做决策（把审批交还桌面端原生流程）
    respond: (decision) => {
      if (done) return; done = true;
      if (timer) clearTimeout(timer);
      pendingPermissions.delete(request_id);
      const payload = decision ? { hookSpecificOutput: { hookEventName: 'PermissionRequest', decision } } : {};
      sendJson(res, 200, payload);
    },
  };
  timer = setTimeout(() => {
    if (done) return;
    log('hook 审批等待手机超时，交还桌面端:', tool_name);
    entry.respond(null);
    broadcast({ type: 'permission_resolved', request_id, allow: false, expired: true, released: true });
  }, HOOK_WAIT_MS);
  res.on('close', () => { if (!done) { done = true; clearTimeout(timer); pendingPermissions.delete(request_id); broadcast({ type: 'permission_resolved', request_id, allow: false, expired: true, released: true }); } });
  pendingPermissions.set(request_id, entry);
  log('hook 审批 → 手机:', tool_name, '| 会话', hookSid.slice(0, 8), '| 桌面模式', body.permission_mode || '');
  broadcast(buildPermissionPayload(request_id, { tool_name, input, description: '', permission_suggestions: suggestions, source: 'hook' }));
}

/** 把所有等待手机的 hook 审批以“不做决策”释放（手机关掉/切换会话/会话结束时），桌面端原生审批框随即出现。 */
function releaseHookPendings(reason) {
  let n = 0;
  for (const [id, p] of [...pendingPermissions.entries()]) {
    if (p.source !== 'hook') continue;
    pendingPermissions.delete(id);
    try { p.respond(null); } catch {}
    broadcast({ type: 'permission_resolved', request_id: id, allow: false, expired: true, released: true, reason });
    n++;
  }
  if (n) log('释放 hook 审批', n, '个（' + reason + '）');
  return n;
}

function startMirror(s) {
  const root = s._root || winRoot();
  if (root.kind === 'wsl') { ensureWslRelay(root); ensureWslLauncher(root); } // 提前把中继/启动器放进 WSL 的 /tmp
  const file = findTranscriptInRoot(root, s.sessionId, s.cwd) || findTranscript(s.sessionId, s.cwd);
  if (!file) { log('找到会话但没有转录文件:', s.sessionId, s.cwd); return false; }
  const socketPath = s.messagingSocketPath || '';
  const token = socketPath ? findSessionKey(root, s.pid, socketPath) : null;
  attachMode = socketPath && token ? 'live' : 'mirror';
  sessionInfo = { session_id: s.sessionId, cwd: s.cwd, model: null, name: s.name || '', permission_mode: '', env: root.kind === 'wsl' ? ('WSL · ' + root.distro) : '' };
  mirror = { sessionId: s.sessionId, pid: s.pid, file, offset: 0, pending: '', lastStatus: '', timer: null, regTimer: null, socketPath, token, root, lastStopText: '', modeSwitches: new Map(), isDesktop: String(s.entrypoint || '').startsWith('claude-desktop') };
  log((attachMode === 'live' ? '真同步（管道可写）' : '只读镜像（无管道）') + '会话:', s.name || s.sessionId, '| pid', s.pid, '| 转录', file, '| 管道', socketPath ? '有' : '无', root.kind === 'wsl' ? '| WSL ' + root.distro : '');
  readNewTranscript(true);               // 历史回放进 transcript（不广播，attach 时统一随 attached/history 下发）
  log('历史回放事件数:', transcript.length);
  mirror.timer = setInterval(readNewTranscript, 250);
  mirror.regTimer = setInterval(pollRegistry, 500);
  applyDesktopStatus(s);
  return true;
}

// =====================================================================
// 子进程模式：本服务拉起的 claude CLI（可写：发送、审批、中断、切换模式）
// =====================================================================
function claudeArgs({ resume, fork, model, permissionMode }) {
  const args = [
    '-p',
    '--input-format', 'stream-json',
    '--output-format', 'stream-json',
    '--verbose',
    '--include-partial-messages',
    '--permission-prompt-tool=stdio',
    '--permission-mode', permissionMode || PERMISSION_MODE,
    // 允许运行中把模式切到 bypassPermissions（CLI 默认拒绝该模式，桌面端自己也带这个参数）
    '--allow-dangerously-skip-permissions',
  ];
  if (model) args.push('--model', String(model).replace(/\s+/g, ''));
  if (resume) {
    args.push('--resume', resume);
    if (fork) args.push('--fork-session');
  }
  return args;
}

/** 在 WSL 里按 Linux 路径找能运行该目录的根（新建会话时用）。 */
function findRootForCwd(cwd) {
  if (typeof cwd !== 'string' || !cwd.startsWith('/')) return null;
  for (const r of wslRoots()) if (cwdExistsIn(r, cwd)) return r;
  return null;
}

/** WSL 里的 claude 可执行文件：优先用桌面端自带的 ccd-cli 最新版本（Linux 路径），其次 PATH 里的 claude。 */
const wslBinCache = new Map();
function wslClaudeBin(root) {
  if (wslBinCache.has(root.id)) return wslBinCache.get(root.id);
  let bin = 'claude';
  try {
    const dir = root.claude + '/remote/ccd-cli';
    const files = fs.readdirSync(dir)
      .map((f) => { try { return { f, m: fs.statSync(dir + '/' + f).mtimeMs }; } catch { return null; } })
      .filter((x) => x && !x.f.startsWith('.'))
      .sort((a, b) => b.m - a.m);
    if (files.length) bin = root.linuxHome + '/.claude/remote/ccd-cli/' + files[0].f;
  } catch { /* 没有 ccd-cli 目录就用 PATH 里的 claude */ }
  wslBinCache.set(root.id, bin);
  return bin;
}

function killChild() {
  spawnSeq++; // 让旧进程的 exit/data 回调全部失效
  if (!child) return;
  const c = child;
  child = null;
  childReady = false;
  try { c.stdin.end(); } catch {}
  try { c.kill(); } catch {}
}

function writeCli(obj) {
  if (!child) return false;
  try { child.stdin.write(JSON.stringify(obj) + '\n'); return true; } catch { return false; }
}

function spawnChild(opts = {}) {
  killChild();
  const mySeq = spawnSeq;
  const cwd = opts.cwd || sessionInfo.cwd || CWD;
  const root = opts.root || childRoot || winRoot();
  stdoutBuf = '';
  childReady = false;
  const args = claudeArgs(opts);
  let c;
  if (root.kind === 'wsl') {
    // 会话在 WSL 里：经 wsl.exe 启动启动器 → 读 WSL settings.json 的 env → 运行 Linux 内的 claude（cwd 用 Linux 路径）
    const bin = wslClaudeBin(root);
    ensureWslLauncher(root);
    log('启动 claude 子进程 [WSL ' + root.distro + ']: cwd =', cwd, '| args =', args.join(' '));
    c = spawn('wsl.exe', ['-d', root.distro, '-u', root.user, '--cd', cwd, '--', 'node', WSL_LAUNCHER_PATH, bin, ...args], { stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
  } else {
    log('启动 claude 子进程: cwd =', cwd, '| args =', args.join(' '));
    // Windows 下用 shell:true 是为了找到 npm 的 claude.cmd；Linux/macOS 直接执行可执行文件
    c = spawn(CLAUDE_BIN, args, { cwd, env: buildChildEnv(), shell: IS_WIN, stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
  }
  child = c;
  broadcast({ type: 'status', state: 'starting' }, { store: false });

  c.stdout.setEncoding('utf8');
  c.stdout.on('data', (chunk) => {
    if (mySeq !== spawnSeq) return;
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
  c.stderr.setEncoding('utf8');
  c.stderr.on('data', (d) => {
    if (mySeq !== spawnSeq) return;
    const t = String(d).trim();
    if (t) log('[claude stderr]', t.slice(0, 300));
  });
  c.on('exit', (code, signal) => {
    if (mySeq !== spawnSeq) return; // 已被切换/杀死替换掉的旧进程
    log('claude 子进程退出', code, signal || '');
    child = null; childReady = false;
    for (const id of pendingPermissions.keys()) broadcast({ type: 'permission_resolved', request_id: id, allow: false, expired: true });
    pendingPermissions.clear();
    busy = false;
    broadcast({ type: 'status', state: 'exited', code });
    broadcast(sessionsPayload(), { store: false });
  });
  c.on('error', (e) => {
    if (mySeq !== spawnSeq) return;
    log('启动 claude 失败:', e.message);
    broadcast({ type: 'notice', text: '启动 claude 失败: ' + e.message });
  });
}

function detailInput(input) {
  try {
    const parts = [];
    for (const k of ['command', 'file_path', 'path', 'pattern', 'url', 'description', 'prompt', 'content', 'old_string', 'new_string']) {
      if (typeof input[k] === 'string' && input[k].trim()) parts.push(k + ': ' + input[k].slice(0, 300));
    }
    return parts.join('\n').slice(0, 800);
  } catch { return ''; }
}

/** 构造 permission_request 事件（实时审批与 attached 重发共用）。 */
function buildPermissionPayload(request_id, req) {
  const name = req.tool_name || '';
  const input = req.input && typeof req.input === 'object' ? req.input : {};
  const suggestions = Array.isArray(req.permission_suggestions) ? req.permission_suggestions : [];
  const base = {
    type: 'permission_request', request_id, tool_name: name,
    description: req.description || '', summary: summarizeInput(name, input),
    detail: detailInput(input), has_suggestions: suggestions.length > 0, kind: 'tool',
    source: req.source || 'control',
  };
  if (name === 'AskUserQuestion' && Array.isArray(input.questions)) {
    base.kind = 'question';
    base.questions = input.questions.map((q) => ({
      question: String(q.question || ''), header: String(q.header || ''), multiSelect: !!q.multiSelect,
      options: Array.isArray(q.options) ? q.options.map((o) => ({ label: String(o.label || ''), description: String(o.description || '') })) : [],
    }));
  } else if (name === 'ExitPlanMode' && typeof input.plan === 'string') {
    base.kind = 'plan';
    base.plan = input.plan.slice(0, 8000);
  }
  if (req.source === 'hook') base.can_release = true; // 真同步：可把审批交还桌面端原生弹窗
  return base;
}

function onCliMessage(m) {
  switch (m.type) {
    case 'system': {
      if (m.subtype === 'init') {
        childReady = true;
        sessionInfo = {
          session_id: m.session_id || sessionInfo.session_id,
          cwd: m.cwd || sessionInfo.cwd,
          model: m.model || sessionInfo.model,
          name: sessionInfo.name || m.name || '',
          permission_mode: m.permissionMode || sessionInfo.permission_mode || PERMISSION_MODE,
          env: sessionInfo.env || '',
        };
        emitSessionEvent();
        broadcast({ type: 'status', state: busy ? 'busy' : 'ready' });
        broadcast(sessionsPayload(), { store: false });
      } else if (m.subtype === 'session_title_changed' && m.title && m.title !== sessionInfo.name) {
        sessionInfo.name = m.title;
        emitSessionEvent();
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
        pendingPermissions.set(m.request_id, { tool_name: req.tool_name, input: req.input || {}, description: req.description || '', suggestions: Array.isArray(req.permission_suggestions) ? req.permission_suggestions : [], source: 'control' });
        broadcast(buildPermissionPayload(m.request_id, req));
      } else {
        log('未处理的 control_request:', req.subtype);
        writeCli({ type: 'control_response', response: { subtype: 'error', request_id: m.request_id, error: 'unsupported' } });
        broadcast({ type: 'notice', text: `暂不支持的交互请求: ${req.subtype}` });
      }
      break;
    }
    case 'control_response': {
      const id = m.response && m.response.request_id;
      const pending = id && pendingControl.get(id);
      if (pending) {
        pendingControl.delete(id);
        if (pending.subtype === 'set_permission_mode') {
          if (m.response.subtype === 'success') {
            const mode = (m.response.response && m.response.response.mode) || pending.mode || '';
            if (mode) { sessionInfo.permission_mode = mode; emitSessionEvent(); }
            broadcast({ type: 'notice', text: `权限模式已切换为: ${mode}` });
          } else {
            // CLI 拒绝切换（如 bypassPermissions 未带 --allow-dangerously-skip-permissions、模式不可用等）：把原因告诉手机并回正标签
            const err = m.response.error || (m.response.response && m.response.response.error) || '未知原因';
            log('切换权限模式失败:', pending.mode, err);
            emitSessionEvent();
            broadcast({ type: 'notice', text: `切换权限模式为 ${pending.mode} 失败：${typeof err === 'string' ? err : JSON.stringify(err).slice(0, 200)}` });
          }
        } else if (pending.subtype === 'interrupt' && m.response.subtype !== 'success') {
          const err = m.response.error || '';
          log('中断请求失败:', err);
          broadcast({ type: 'notice', text: '中断请求失败' + (err ? '：' + err : '') });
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
      broadcast(sessionsPayload(), { store: false });
      break;
    }
    default:
      break; // hook_started / thinking_tokens 等噪声事件不转发
  }
}

// =====================================================================
// 会话附加 / 切换
// =====================================================================
function attachedPayload() {
  const live = attachMode === 'live';
  return {
    type: 'attached',
    session_id: sessionInfo.session_id,
    mode: attachMode,
    live,
    readonly: attachMode === 'mirror',
    writable: live || attachMode === 'child',
    // 真同步：中断走 cc-msg 管道的 priority:"now"；审批/问答/计划走 PermissionRequest hook（需在用户设置里装好 hook）
    can_interrupt: attachMode === 'child' || (live && !!(mirror && mirror.token)),
    can_set_mode: attachMode === 'child' || (live && !!(mirror && mirror.isDesktop)),
    hook_installed: hookInstalled(mirror && mirror.root),
    cwd: sessionInfo.cwd, model: sessionInfo.model, name: sessionInfo.name, env: sessionInfo.env || '',
    busy, permission_mode: sessionInfo.permission_mode,
    pending: [...pendingPermissions.entries()].map(([request_id, p]) => buildPermissionPayload(request_id, {
      tool_name: p.tool_name, input: p.input, description: p.description, permission_suggestions: p.suggestions, source: p.source,
    })),
  };
}
function broadcastAttached() {
  broadcast(attachedPayload(), { store: false });
  broadcast({ type: 'history', items: transcript }, { store: false });
}

function resetConversation() {
  releaseHookPendings('切换会话');
  transcript = [];
  seq = 0;
  pendingPermissions.clear();
  pendingControl.clear();
  busy = false;
  attachMode = 'none';
  childRoot = null;
}

function detachCurrent() {
  killChild();
  if (mirror) {
    clearInterval(mirror.timer); clearInterval(mirror.regTimer);
    mirror = null;
  }
}

/** 手机端打开某个会话。live 桌面会话 → 只读镜像；fork=true → 派生副本由手机控制；历史会话 → 直接续接。 */
function attachSession(sid, fork) {
  if (!sid) return;
  if (attachMode !== 'none' && sessionInfo.session_id === sid && !fork) { broadcastAttached(); return; }

  const live = listLiveSessions().find((s) => s.sessionId === sid) || null;
  let histFile = (live && live._root && findTranscriptInRoot(live._root, sid, live.cwd)) || findTranscript(sid, live ? live.cwd : '');
  let meta = { cwd: live ? live.cwd : '', name: live ? (live.name || '') : '', model: null, firstPrompt: '' };
  if (histFile) {
    try {
      const m = extractHistoryMeta(histFile, fs.statSync(histFile).size);
      meta = { cwd: meta.cwd || m.cwd, name: meta.name || m.name || m.firstPrompt, model: m.model };
    } catch {}
  }

  if (live && !fork) {
    detachCurrent(); resetConversation();
    if (!startMirror(live)) { broadcast({ type: 'notice', text: '找不到该会话的转录文件' }, { store: false }); broadcast(sessionsPayload(), { store: false }); return; }
    log('客户端打开会话（只读镜像）:', live.name || sid);
    broadcastAttached();
    return;
  }

  // 需要拉起自己的 CLI 子进程：历史会话直接续接；运行中的桌面会话 fork 成副本（不动桌面端）
  const cwd = meta.cwd || CWD;
  // 会话属于哪个根：先看运行中的进程，再看 cwd 是不是 WSL 里的 Linux 路径，最后看转录文件在哪
  const root = (live && live._root) || findRootForCwd(cwd) || (histFile && rootOfFile(histFile)) || winRoot();
  if (!cwdExistsIn(root, cwd)) { broadcast({ type: 'notice', text: '会话目录不存在，无法打开: ' + cwd }, { store: false }); return; }
  // 同一会话在别的根（如本机 ssh 存根）也有转录时，回放改用所选根里的那份
  if (!histFile || !histFile.startsWith(root.claude)) {
    const p = findTranscriptInRoot(root, sid, cwd);
    if (p) histFile = p;
  }

  // 模型选择：桌面端会话的 --model 形如 "claude-fable-5[1m]"，转录里记录的是去掉后缀的 "claude-fable-5"。
  // 续接旧会话时优先沿用其模型；拿不准就用桌面端默认模型。
  const metaModel = meta.model ? String(meta.model).replace(/\[[^\]]*\]$/, '') : '';
  const resumeModel = MODEL || (metaModel ? metaModel + '[1m]' : NEW_SESSION_MODEL);
  const wslEnv = root.kind === 'wsl' ? ('WSL · ' + root.distro) : '';
  detachCurrent(); resetConversation();
  attachMode = 'child';
  childRoot = root;
  sessionInfo = { session_id: sid, cwd, model: metaModel || NEW_SESSION_MODEL, name: meta.name || '', permission_mode: PERMISSION_MODE, env: wslEnv };
  if (histFile && fs.existsSync(histFile)) loadHistoryFromTranscript(histFile); // 先回放旧内容
  log('客户端打开会话（' + (fork ? '派生副本' : '续接') + '）:', meta.name || sid, '| cwd', cwd, wslEnv ? '| ' + wslEnv : '');
  broadcastAttached();
  spawnChild({ resume: sid, fork, cwd, model: resumeModel, permissionMode: PERMISSION_MODE, root });
  broadcast(sessionsPayload(), { store: false });
}

function startNewSession(cwdArg) {
  const raw = cwdArg && cwdArg.trim() ? cwdArg.trim() : '';
  // Linux 风格的路径（/home/...）表示在 WSL 里新建会话；Windows 路径按本机处理
  const root = raw.startsWith('/') ? findRootForCwd(raw) : winRoot();
  const cwd = raw.startsWith('/') ? raw : path.resolve(raw || CWD || os.homedir());
  if (!root || !cwdExistsIn(root, cwd)) { broadcast({ type: 'notice', text: '目录不存在: ' + cwd }, { store: false }); return; }
  const wslEnv = root.kind === 'wsl' ? ('WSL · ' + root.distro) : '';
  detachCurrent(); resetConversation();
  attachMode = 'child';
  childRoot = root;
  sessionInfo = { session_id: null, cwd, model: NEW_SESSION_MODEL.replace(/\[[^\]]*\]$/, ''), name: '', permission_mode: PERMISSION_MODE, env: wslEnv };
  log('客户端新建会话:', cwd, wslEnv ? '| ' + wslEnv : '');
  broadcastAttached();
  spawnChild({ cwd, model: NEW_SESSION_MODEL, permissionMode: PERMISSION_MODE, root });
  broadcast(sessionsPayload(), { store: false });
}

// =====================================================================
// 客户端 → 服务端
// =====================================================================
const MIRROR_HINT = '当前会话只读（找不到消息管道或令牌）：请在桌面端操作；或点「续接副本」创建副本后由手机控制。';
const LIVE_HINT_INTERRUPT = '真同步模式下无法从手机中断原会话的生成，请在桌面端点停止；或在手机「续接副本」后由手机控制。';
const LIVE_HINT_MODE = '真同步模式下，权限模式由桌面端原会话进程持有，手机端只能查看不能修改；请在桌面端切换，或点「续接副本」后在手机切换。';

function handleClientMessage(ws, msg) {
  if (!msg || typeof msg !== 'object') return;
  switch (msg.type) {
    case 'list_sessions':
      sendTo(ws, sessionsPayload());
      break;
    case 'attach_session':
      attachSession(String(msg.session_id || ''), !!msg.fork);
      break;
    case 'new_session':
      startNewSession(typeof msg.cwd === 'string' ? msg.cwd : '');
      break;
    case 'user_message': {
      const text = typeof msg.text === 'string' ? msg.text.trim() : '';
      if (!text) return;
      if (attachMode === 'mirror') { sendTo(ws, { type: 'notice', text: MIRROR_HINT }); return; }
      if (attachMode === 'live') {
        if (!mirror || !mirror.token) { sendTo(ws, { type: 'notice', text: MIRROR_HINT }); return; }
        pipeInject(mirror, text).then((r) => {
          if (r.ok) {
            log('已通过管道向原会话注入消息:', text.slice(0, 40));
            // 不回显 notice：原会话会把这条消息记成 queued_command attachment，镜像轮询会把它转成 user 事件广播给所有客户端
          } else {
            log('管道注入失败:', r.error);
            broadcast({ type: 'notice', text: '发送到原会话失败：' + (r.error || '未知错误') + '。可点「续接副本」后由手机控制。' });
          }
        });
        return;
      }
      if (attachMode !== 'child') { sendTo(ws, { type: 'notice', text: '请先在会话列表里选择一个会话' }); return; }
      if (!child) spawnChild({ resume: sessionInfo.session_id || undefined, cwd: sessionInfo.cwd, model: sessionInfo.model || undefined, permissionMode: sessionInfo.permission_mode || PERMISSION_MODE, root: childRoot || winRoot() });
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
      if (pending.source === 'hook') {
        // 真同步：把手机端的决定作为 PermissionRequest hook 的决策返回给桌面端 CLI
        let decision = buildHookDecision(pending, msg, allow);
        // 手机端先前在模式菜单里选过新权限模式：顺带在下一次允许决策里下发 setMode（若桌面端会话允许）
        if (allow && mirror && mirror.desiredMode && !(decision.updatedPermissions || []).some((x) => x && x.type === 'setMode')) {
          decision.updatedPermissions = [...(decision.updatedPermissions || []), { type: 'setMode', mode: mirror.desiredMode, destination: 'session' }];
          sessionInfo.permission_mode = mirror.desiredMode;
          mirror.desiredMode = '';
          emitSessionEvent();
          broadcast({ type: 'notice', text: `已随审批下发权限模式切换 → ${sessionInfo.permission_mode}` });
        }
        try { pending.respond(decision); } catch (e) { log('回写 hook 决策失败:', e.message); }
        broadcast({ type: 'permission_resolved', request_id: id, allow });
        break;
      }
      let response;
      if (allow) {
        let updatedInput = (msg.updated_input && typeof msg.updated_input === 'object') ? msg.updated_input : pending.input;
        if (pending.tool_name === 'AskUserQuestion' && msg.answers && typeof msg.answers === 'object') {
          updatedInput = { ...pending.input, answers: msg.answers };
        }
        response = { behavior: 'allow', updatedInput };
        if (msg.use_suggestions && pending.suggestions && pending.suggestions.length) response.updatedPermissions = pending.suggestions;
      } else {
        response = { behavior: 'deny', message: typeof msg.message === 'string' && msg.message ? msg.message : '用户在远程端拒绝了此操作' };
      }
      writeCli({ type: 'control_response', response: { subtype: 'success', request_id: id, response } });
      broadcast({ type: 'permission_resolved', request_id: id, allow });
      if (allow && pending.tool_name === 'ExitPlanMode') {
        // 批准计划后切到“自动接受编辑”，与桌面端 / Paseo 的行为一致
        const rid = 'mode-' + crypto.randomUUID();
        pendingControl.set(rid, { subtype: 'set_permission_mode', mode: 'acceptEdits' });
        writeCli({ type: 'control_request', request_id: rid, request: { subtype: 'set_permission_mode', mode: 'acceptEdits' } });
      }
      break;
    }
    case 'permission_release': {
      // “在桌面端处理”：释放 hook 审批（回 {}，不做决策），桌面端会弹原生审批框
      const pending = pendingPermissions.get(msg.request_id);
      if (!pending || pending.source !== 'hook') return;
      pendingPermissions.delete(msg.request_id);
      try { pending.respond(null); } catch {}
      broadcast({ type: 'permission_resolved', request_id: msg.request_id, allow: false, released: true });
      break;
    }
    case 'interrupt': {
      if (attachMode === 'mirror') { sendTo(ws, { type: 'notice', text: MIRROR_HINT }); break; }
      if (attachMode === 'live') {
        if (!mirror || !mirror.token) { sendTo(ws, { type: 'notice', text: MIRROR_HINT }); break; }
        // 1) 有等待手机确认的 hook 审批：直接以 deny + interrupt 结束这一轮，并释放 hook
        const hookPending = [...pendingPermissions.entries()].filter(([, p]) => p.source === 'hook');
        if (hookPending.length) {
          for (const [id, p] of hookPending) {
            pendingPermissions.delete(id);
            try { p.respond({ behavior: 'deny', message: '用户已从手机端中断了当前任务', interrupt: true }); } catch {}
            broadcast({ type: 'permission_resolved', request_id: id, allow: false, interrupted: true });
          }
          broadcast({ type: 'notice', text: '已中断当前任务' });
          break;
        }
        // 2) 否则通过消息管道发 priority:"now" 帧：CLI 会立即中止正在生成的回合
        mirror.lastStopText = REMOTE_STOP_TEXT;
        pipeInject(mirror, REMOTE_STOP_TEXT, { priority: 'now' }).then((r) => {
          if (r.ok) { log('已通过管道发送中断（priority=now）'); broadcast({ type: 'notice', text: '已发送中断请求' }); }
          else { log('中断发送失败:', r.error); broadcast({ type: 'notice', text: '中断发送失败：' + (r.error || '未知错误') }); }
        });
        break;
      }
      if (attachMode !== 'child' || !child) { sendTo(ws, { type: 'notice', text: '当前没有可中断的会话' }); break; }
      const request_id = 'int-' + crypto.randomUUID();
      pendingControl.set(request_id, { subtype: 'interrupt' });
      writeCli({ type: 'control_request', request_id, request: { subtype: 'interrupt' } });
      broadcast({ type: 'notice', text: '已发送中断请求' });
      break;
    }
    case 'set_permission_mode': {
      if (attachMode === 'mirror') { sendTo(ws, { type: 'notice', text: MIRROR_HINT }); break; }
      const mode = String(msg.mode || '');
      if (!PERMISSION_MODES.includes(mode)) { sendTo(ws, { type: 'notice', text: '不支持的权限模式: ' + mode }); break; }
      if (attachMode === 'live') {
        // 原会话的权限模式由桌面端进程自己持有：cc-msg 管道只能注入用户消息，没有“改模式”的控制帧，
        // 也不能靠让原会话里的 Claude 调 set_session_permission_mode 工具（桌面端不把它开放给模型自动调用）。
        // 唯一可靠的通道是 PermissionRequest hook 的决策：先记下目标模式，在下一次手机端批准的审批里
        // 随 updatedPermissions:[{type:'setMode'}] 下发给 CLI；CLI 接受后下一轮转录会带上实际的 permissionMode。
        if (!mirror || !mirror.token || !mirror.isDesktop) { sendTo(ws, { type: 'notice', text: LIVE_HINT_MODE }); break; }
        if (mode === sessionInfo.permission_mode && !mirror.desiredMode) { sendTo(ws, { type: 'notice', text: `当前已是 ${mode} 模式` }); break; }
        mirror.desiredMode = mode;
        log('真同步：记下目标权限模式', mode, '（下次手机端批准的审批随 hook 决策下发）');
        broadcast({ type: 'notice', text: `已设为待生效：权限模式 ${mode} 会在下一次手机端批准的审批中下发给原会话。真同步下原会话的模式由桌面端进程持有，若桌面端拒绝该切换（尤其是 bypassPermissions），请到桌面端确认，或点「续接副本」在手机端直接切换。` });
        emitSessionEvent(); // 标签回到真实模式（待生效的目标模式不会提前显示成已切换）
        break;
      }
      if (attachMode !== 'child' || !child) { sendTo(ws, { type: 'notice', text: '当前没有可切换模式的会话' }); break; }
      const request_id = 'mode-' + crypto.randomUUID();
      pendingControl.set(request_id, { subtype: 'set_permission_mode', mode });
      writeCli({ type: 'control_request', request_id, request: { subtype: 'set_permission_mode', mode } });
      break;
    }
    case 'ping':
      sendTo(ws, { type: 'pong' });
      break;
  }
}

// ---------- HTTP + WebSocket ----------
const PUBLIC_DIR = path.join(__dirname, 'public');
const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://x');
  if (url.pathname === '/hook/permission') {
    handleHookHttp(req, res).catch((e) => { log('hook 处理出错:', e.message); sendJson(res, 200, {}); });
    return;
  }
  if (url.pathname === '/health') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ ok: true, service: 'claude-remote', mode: attachMode, session_id: sessionInfo.session_id, busy, hasChild: !!child, hasPipe: !!(mirror && mirror.token), hookInstalled: hookInstalled(), wslHookInstalled: wslRoots().map((r) => ({ distro: r.distro, installed: hookInstalled(r) })), wslRoots: wslRoots().length, hookHits, clients: clients.size, cwd: sessionInfo.cwd || CWD, platform: process.platform }));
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
server.on('upgrade', (req, socket) => { log('ws upgrade 请求:', req.url, 'from', req.socket.remoteAddress); socket.on('error', (e) => log('upgrade socket error:', e.message)); });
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
        sendTo(ws, { type: 'hello', cwd: CWD, default_cwd: CWD, active: attachMode !== 'none' ? sessionInfo.session_id : null, busy, mode: attachMode, platform: process.platform });
        sendTo(ws, sessionsPayload());
        if (attachMode !== 'none') { // 服务端已有活动会话（重连或另一台设备正在使用）→ 直接进入
          sendTo(ws, attachedPayload());
          sendTo(ws, { type: 'history', items: transcript });
        }
      } else {
        sendTo(ws, { type: 'auth_failed' });
        ws.close(4003, 'bad token');
      }
      return;
    }
    try { handleClientMessage(ws, msg); } catch (e) { log('处理客户端消息出错:', e.message); }
  });
  ws.on('close', () => { clearTimeout(authTimer); clients.delete(ws); if (clients.size === 0) releaseHookPendings('手机已断开'); });
  ws.on('error', () => { clearTimeout(authTimer); clients.delete(ws); if (clients.size === 0) releaseHookPendings('手机已断开'); });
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
  console.log(' Claude 远程桥接服务已启动');
  console.log(' 访问令牌 :', TOKEN, '  (手机端/浏览器里填这个)');
  console.log(' 本机地址 : ws://127.0.0.1:' + PORT + '/ws');
  for (const ip of ips) console.log(' 局域网   : ws://' + ip + ':' + PORT + '/ws');
  console.log(' 浏览器测试: http://127.0.0.1:' + PORT + '/');
  console.log(' 新会话默认目录:', CWD);
  console.log('==============================================');
  if (SESSION_ARG) attachSession(SESSION_ARG, false);
});

function shutdown() {
  detachCurrent();
  try { wss.close(); server.close(); } catch {}
  process.exit(0);
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
