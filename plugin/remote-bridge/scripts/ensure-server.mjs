#!/usr/bin/env node
// Claude 远程控制 · SessionStart hook（完全自包含插件版）：
//   1. 原子加锁后初始化 ~/.claude-remote/config.json（默认本机 + Tailscale，高强度随机令牌与 hookSecret）
//   2. 幂等注册 PermissionRequest HTTP hook（仅操作本插件条目，不清空异常 settings.json）
//   3. 通过 --config 传递配置启动内置 server/server.js，避免 --token 暴露在命令行参数中
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import crypto from 'node:crypto';
import { spawn, spawnSync, execFile } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const IS_WIN = process.platform === 'win32';
const CONF_DIR = path.join(os.homedir(), '.claude-remote');
const CONF_FILE = path.join(CONF_DIR, 'config.json');
const LOG_FILE = path.join(CONF_DIR, 'server.log');
const LOCK_FILE = path.join(CONF_DIR, 'spawn.lock');
const SETTINGS = path.join(os.homedir(), '.claude', 'settings.json');

function genSecret() { return crypto.randomBytes(24).toString('base64url'); }
function tokenHashOf(t) { return crypto.createHash('sha256').update(String(t || '')).digest('hex').slice(0, 16); }
function normPath(p) { const r = path.resolve(String(p || '')); return IS_WIN ? r.toLowerCase() : r; }

function readJsonStrict(file) {
  let raw;
  try { raw = fs.readFileSync(file, 'utf8'); }
  catch (e) {
    if (e && e.code === 'ENOENT') return { ok: true, missing: true, data: null };
    return { ok: false, missing: false, error: e.message || String(e) };
  }
  try {
    const data = JSON.parse(raw);
    if (!data || typeof data !== 'object' || Array.isArray(data)) return { ok: false, missing: false, error: 'root not object' };
    return { ok: true, missing: false, data };
  } catch (e) { return { ok: false, missing: false, error: e.message || String(e) }; }
}

function writeJsonAtomic(file, obj, { dirMode = 0o700, fileMode = 0o600 } = {}) {
  const dir = path.dirname(file);
  fs.mkdirSync(dir, { recursive: true, mode: dirMode });
  if (!IS_WIN) { try { fs.chmodSync(dir, dirMode); } catch {} }
  const tmp = file + '.' + process.pid + '.' + Date.now() + '.tmp';
  fs.writeFileSync(tmp, JSON.stringify(obj, null, 2) + '\n', { encoding: 'utf8', mode: fileMode });
  if (!IS_WIN) { try { fs.chmodSync(tmp, fileMode); } catch {} }
  fs.renameSync(tmp, file);
}

function pruneBackups(file, keep = 5) {
  try {
    const dir = path.dirname(file);
    const prefix = path.basename(file) + '.bak-claude-remote-';
    const baks = fs.readdirSync(dir)
      .filter((n) => n.startsWith(prefix))
      .map((n) => { const full = path.join(dir, n); let m = 0; try { m = fs.statSync(full).mtimeMs; } catch {} return { full, m }; })
      .sort((a, b) => b.m - a.m);
    for (const old of baks.slice(keep)) { try { fs.unlinkSync(old.full); } catch {} }
  } catch {}
}

function isPidAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try { process.kill(pid, 0); return true; } catch (e) { return !!(e && e.code === 'EPERM'); }
}

function acquireLock() {
  try { fs.mkdirSync(CONF_DIR, { recursive: true, mode: 0o700 }); } catch {}
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const fd = fs.openSync(LOCK_FILE, 'wx', 0o600);
      try { fs.writeFileSync(fd, JSON.stringify({ pid: process.pid, at: Date.now() })); } finally { fs.closeSync(fd); }
      return true;
    } catch (e) {
      if (!e || e.code !== 'EEXIST') return false;
      try {
        const st = fs.statSync(LOCK_FILE);
        let ownerPid = 0;
        try {
          const raw = fs.readFileSync(LOCK_FILE, 'utf8').trim();
          ownerPid = raw.startsWith('{') ? Number(JSON.parse(raw).pid) : Number(raw);
        } catch {}
        const stale = (Date.now() - st.mtimeMs >= 15000) || (ownerPid > 0 && !isPidAlive(ownerPid));
        if (!stale) return false;
        const staleTmp = LOCK_FILE + '.stale.' + process.pid;
        try { fs.renameSync(LOCK_FILE, staleTmp); fs.unlinkSync(staleTmp); } catch { try { fs.unlinkSync(LOCK_FILE); } catch {} }
      } catch { return false; }
    }
  }
  return false;
}

function releaseLock() {
  try {
    const raw = fs.readFileSync(LOCK_FILE, 'utf8').trim();
    const pid = raw.startsWith('{') ? Number(JSON.parse(raw).pid) : Number(raw);
    if (!pid || pid === process.pid) fs.unlinkSync(LOCK_FILE);
  } catch {}
}

function ensureConfig() {
  const res = readJsonStrict(CONF_FILE);
  if (!res.ok) return null; // 损坏配置绝不覆盖
  const prev = res.data || {};
  const needWrite = !prev.port || !prev.token || !prev.hookSecret || !prev.host || typeof prev.allowLan !== 'boolean';
  const rawPort = Number(prev.port || process.env.CLAUDE_REMOTE_PORT || 8787);
  const cfg = {
    ...prev,
    host: String(prev.host || process.env.CLAUDE_REMOTE_HOST || 'auto').trim() || 'auto',
    allowLan: typeof prev.allowLan === 'boolean' ? prev.allowLan : /^(1|true|yes)$/i.test(String(process.env.CLAUDE_REMOTE_LAN || '')),
    port: (Number.isInteger(rawPort) && rawPort >= 1 && rawPort <= 65535) ? rawPort : 8787,
    token: String(prev.token || process.env.CLAUDE_REMOTE_TOKEN || genSecret()),
    hookSecret: String(prev.hookSecret || process.env.CLAUDE_REMOTE_HOOK_SECRET || genSecret()),
    cwd: String(prev.cwd || process.env.CLAUDE_REMOTE_CWD || os.homedir()),
    followDesktop: typeof prev.followDesktop === 'boolean' ? prev.followDesktop : true,
  };
  if (needWrite) {
    try { writeJsonAtomic(CONF_FILE, cfg, { dirMode: 0o700, fileMode: 0o600 }); } catch {}
  }
  return cfg;
}

function wslSettingsTargets() {
  if (!IS_WIN) return [];
  const targets = [];
  try {
    const r = spawnSync('wsl.exe', ['-l', '--running', '-q'], { timeout: 2500, windowsHide: true });
    const out = r && r.stdout ? r.stdout.toString('utf16le').replace(/\u0000/g, '') : '';
    for (const distro of out.split(/\r?\n/).map((s) => s.trim()).filter(Boolean)) {
      if (/^docker-desktop/i.test(distro)) continue;
      const base = '//wsl.localhost/' + distro;
      let users = [];
      try { users = fs.readdirSync(base + '/home'); } catch { continue; }
      for (const h of users.map((u) => ({ user: u, home: '/home/' + u })).concat([{ user: 'root', home: '/root' }])) {
        try { if (!fs.statSync(base + h.home + '/.claude').isDirectory()) continue; } catch { continue; }
        targets.push({ file: base + h.home + '/.claude/settings.json', distro, user: h.user, linuxFile: h.home + '/.claude/settings.json' });
      }
    }
  } catch {}
  return targets;
}

function isOurHookUrl(rawUrl, port) {
  try {
    const u = new URL(String(rawUrl || ''));
    if (u.protocol !== 'http:' || u.hostname !== '127.0.0.1') return false;
    if (u.pathname.replace(/\/$/, '') !== '/hook/permission') return false;
    if (u.searchParams.get('app') === 'claude-remote') return true;
    return port != null && Number(u.port || 80) === Number(port);
  } catch { return false; }
}

function ensurePermissionHook(port, hookSecret) {
  const qs = hookSecret ? `?app=claude-remote&s=${encodeURIComponent(hookSecret)}` : '?app=claude-remote';
  const targetUrl = `http://127.0.0.1:${port}/hook/permission${qs}`;
  const targets = [{ file: SETTINGS }, ...wslSettingsTargets()];
  for (const t of targets) {
    try {
      const res = readJsonStrict(t.file);
      if (!res.ok) continue; // 解析失败绝不覆盖用户 settings.json
      const settings = res.data || {};
      const arr = (settings.hooks && Array.isArray(settings.hooks.PermissionRequest)) ? settings.hooks.PermissionRequest : [];
      const exact = arr.some((e) => e && Array.isArray(e.hooks) && e.hooks.some((h) => h && h.type === 'http' && String(h.url || '') === targetUrl));
      if (exact) continue;
      if (fs.existsSync(t.file)) {
        const ts = new Date().toISOString().replace(/[:.]/g, '-');
        const bak = t.file + '.bak-claude-remote-' + ts;
        try {
          fs.copyFileSync(t.file, bak);
          if (!IS_WIN) { try { fs.chmodSync(bak, 0o600); } catch {} }
          if (t.distro) {
            spawnSync('wsl.exe', ['-d', t.distro, '-u', t.user, '--', 'chmod', '600', t.linuxFile + '.bak-claude-remote-' + ts], { timeout: 2500, windowsHide: true });
          }
          pruneBackups(t.file, 5);
        } catch {}
      }
      if (!settings.hooks || typeof settings.hooks !== 'object') settings.hooks = {};
      let found = false;
      const cleaned = [];
      for (const entry of arr) {
        if (!entry || typeof entry !== 'object' || !Array.isArray(entry.hooks)) { cleaned.push(entry); continue; }
        const ours = entry.hooks.filter((h) => h && h.type === 'http' && isOurHookUrl(h.url, port));
        const others = entry.hooks.filter((h) => !(h && h.type === 'http' && isOurHookUrl(h.url, port)));
        if (!ours.length) { cleaned.push(entry); continue; }
        if (others.length) { cleaned.push({ ...entry, hooks: others }); }
        else if (!found) { cleaned.push({ ...entry, matcher: entry.matcher ?? '', hooks: [{ type: 'http', url: targetUrl, timeout: 600 }] }); found = true; }
      }
      if (!found) cleaned.push({ matcher: '', hooks: [{ type: 'http', url: targetUrl, timeout: 600 }] });
      settings.hooks.PermissionRequest = cleaned;
      writeJsonAtomic(t.file, settings, { dirMode: 0o700, fileMode: 0o600 });
      if (t.distro) {
        try { spawnSync('wsl.exe', ['-d', t.distro, '-u', t.user, '--', 'chmod', '600', t.linuxFile], { timeout: 2500, windowsHide: true }); } catch {}
      }
    } catch {}
  }
}

function isClaudeDesktopRunning() {
  return new Promise((resolve) => {
    if (IS_WIN) {
      execFile('tasklist.exe', ['/FI', 'IMAGENAME eq Claude.exe', '/NH'], { windowsHide: true, timeout: 3000 }, (err, stdout) => {
        if (err) { resolve('unknown'); return; }
        resolve(/claude\.exe/i.test(String(stdout || '')) ? 'running' : 'stopped');
      });
      return;
    }
    if (process.platform === 'darwin') {
      execFile('pgrep', ['-x', 'Claude'], { timeout: 3000 }, (err) => {
        if (!err) { resolve('running'); return; }
        resolve(err.code === 1 ? 'stopped' : 'unknown');
      });
      return;
    }
    if (process.platform === 'linux') {
      execFile('pgrep', ['-fi', 'claude-desktop'], { timeout: 3000 }, (err) => {
        if (!err) { resolve('running'); return; }
        resolve(err.code === 1 ? 'stopped' : 'unknown');
      });
      return;
    }
    resolve('running');
  });
}

function getHealth(port, hookSecret, timeoutMs = 800) {
  return new Promise((resolve) => {
    let done = false;
    const fin = (v) => { if (!done) { done = true; resolve(v); } };
    const headers = hookSecret ? { 'X-Hook-Secret': hookSecret } : {};
    const req = http.get({ host: '127.0.0.1', port, path: '/health', headers, timeout: timeoutMs }, (res) => {
      let s = '';
      res.setEncoding('utf8');
      res.on('data', (c) => (s += c));
      res.on('end', () => { try { const j = JSON.parse(s); fin(j && j.ok === true ? j : null); } catch { fin(null); } });
    });
    req.on('error', () => fin(null));
    req.on('timeout', () => { try { req.destroy(); } catch {} fin(null); });
  });
}

function postShutdown(port, hookSecret, timeoutMs = 1000) {
  return new Promise((resolve) => {
    let done = false;
    const fin = (v) => { if (!done) { done = true; resolve(v); } };
    const headers = hookSecret ? { 'X-Hook-Secret': hookSecret } : {};
    const req = http.request({ host: '127.0.0.1', port, path: '/shutdown', method: 'POST', headers, timeout: timeoutMs }, (res) => {
      res.resume();
      res.on('end', () => fin(res.statusCode === 200));
    });
    req.on('error', () => fin(false));
    req.on('timeout', () => { try { req.destroy(); } catch {} fin(false); });
    req.end();
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function findServerJs(cfg) {
  const candidates = [
    path.resolve(__dirname, '..', 'server', 'server.js'),
    cfg.serverDir ? path.join(cfg.serverDir, 'server.js') : '',
    path.resolve(__dirname, '..', '..', '..', 'server', 'server.js'),
  ].filter(Boolean);
  return candidates.find((p) => { try { return fs.statSync(p).isFile(); } catch { return false; } }) || '';
}

async function main() {
  const locked = acquireLock();
  if (!locked) {
    // 另一进程正在初始化/启动：短暂等待其就绪即可退出
    const cur = readJsonStrict(CONF_FILE);
    const p = (cur.ok && cur.data && Number(cur.data.port)) || 8787;
    const hs = (cur.ok && cur.data && cur.data.hookSecret) || '';
    for (let i = 0; i < 20; i++) { await sleep(200); if (await getHealth(p, hs)) return; }
    return;
  }
  try {
    const cfg = ensureConfig();
    if (!cfg) return;
    const port = Number(cfg.port || 8787);
    const followDesktop = cfg.followDesktop !== false;
    const forceStart = process.argv.includes('--force');

    if (followDesktop && !forceStart && (await isClaudeDesktopRunning()) === 'stopped') return;

    if (cfg.autoHook !== false) ensurePermissionHook(port, cfg.hookSecret);

    const serverJs = findServerJs(cfg);
    if (!serverJs) return;
    let diskMtime = 0;
    try { diskMtime = Math.round(fs.statSync(serverJs).mtimeMs); } catch {}
    const expectedTokenHash = tokenHashOf(cfg.token);

    const h = await getHealth(port, cfg.hookSecret);
    if (h) {
      const pathChanged = h.scriptPath && normPath(h.scriptPath) !== normPath(serverJs);
      const mtimeChanged = diskMtime && h.scriptMtime && h.scriptMtime !== diskMtime;
      const modeChanged = typeof h.followDesktop === 'boolean' && h.followDesktop !== followDesktop;
      const tokenChanged = h.tokenHash && h.tokenHash !== expectedTokenHash;
      const bindChanged = (h.host && h.host !== cfg.host) || (typeof h.allowLan === 'boolean' && h.allowLan !== Boolean(cfg.allowLan));
      if ((!pathChanged && !mtimeChanged && !modeChanged && !tokenChanged && !bindChanged) || h.busy || (h.clients || 0) > 0) return;
      const ok = await postShutdown(port, cfg.hookSecret);
      if (!ok) return;
      for (let i = 0; i < 15; i++) { await sleep(150); if (!(await getHealth(port, cfg.hookSecret, 300))) break; }
    }

    let outFd = null;
    try {
      outFd = fs.openSync(LOG_FILE, 'a', 0o600);
      if (!IS_WIN) { try { fs.chmodSync(LOG_FILE, 0o600); } catch {} }
    } catch {}
    try {
      const args = [serverJs, '--config', CONF_FILE, '--port', String(port)];
      if (followDesktop) args.push('--follow-desktop');
      const child = spawn(process.execPath, args, {
        cwd: path.dirname(serverJs),
        detached: true,
        stdio: ['ignore', outFd ?? 'ignore', outFd ?? 'ignore'],
        windowsHide: true,
        env: process.env,
      });
      child.unref();
    } catch { /* 拉起失败不影响会话 */ }
    finally {
      if (outFd != null) { try { fs.closeSync(outFd); } catch {} }
    }
    for (let i = 0; i < 20; i++) { await sleep(200); if (await getHealth(port, cfg.hookSecret)) break; }
  } finally {
    releaseLock();
  }
}

main().then(() => process.exit(0)).catch(() => process.exit(0));
