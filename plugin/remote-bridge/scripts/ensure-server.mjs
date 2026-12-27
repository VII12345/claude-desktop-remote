#!/usr/bin/env node
// Claude 远程控制 · SessionStart hook（完全自包含插件版）：
//   1. 首次运行自动初始化 ~/.claude-remote/config.json（端口 / 令牌 / followDesktop: true）
//   2. 首次运行自动往 ~/.claude/settings.json（及运行中的 WSL）幂等注册 PermissionRequest HTTP hook
//   3. 优先使用插件内置的 ../server/server.js（含内置 ws 依赖与网页端，不依赖外部代码仓库）
//   4. 默认 followDesktop=true：仅当 Claude 桌面端在运行时拉起 server.js（带 --follow-desktop），桌面端关闭后同步退出
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import { spawn, spawnSync, execFile } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const CONF_DIR = path.join(os.homedir(), '.claude-remote');
const CONF_FILE = path.join(CONF_DIR, 'config.json');
const LOG_FILE = path.join(CONF_DIR, 'server.log');
const LOCK_FILE = path.join(CONF_DIR, 'spawn.lock');
const SETTINGS = path.join(os.homedir(), '.claude', 'settings.json');
const HOOK_URL_RE = /^http:\/\/127\.0\.0\.1:\d+\/hook\/permission\/?$/;

function readJson(file) {
  try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return null; }
}
function writeJson(file, obj) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(obj, null, 2) + '\n');
}

function ensureConfig() {
  const prev = readJson(CONF_FILE);
  if (prev && prev.port && prev.token) return prev;
  const cfg = {
    ...(prev || {}),
    port: Number((prev && prev.port) || process.env.CLAUDE_REMOTE_PORT || 8787),
    token: String((prev && prev.token) || process.env.CLAUDE_REMOTE_TOKEN || Math.floor(100000 + Math.random() * 900000)),
    cwd: String((prev && prev.cwd) || process.env.CLAUDE_REMOTE_CWD || os.homedir()),
    followDesktop: prev && typeof prev.followDesktop === 'boolean' ? prev.followDesktop : true,
  };
  try { writeJson(CONF_FILE, cfg); } catch {}
  return cfg;
}

// 幂等注册 PermissionRequest HTTP hook：用户只装插件（未跑 install.mjs）也能自动启用审批/问答转发
function wslSettingsTargets() {
  if (process.platform !== 'win32') return [];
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

function ensurePermissionHook(port) {
  const targetUrl = `http://127.0.0.1:${port}/hook/permission`;
  const targets = [{ file: SETTINGS }, ...wslSettingsTargets()];
  for (const t of targets) {
    try {
      const settings = readJson(t.file) || {};
      const arr = (settings.hooks && Array.isArray(settings.hooks.PermissionRequest)) ? settings.hooks.PermissionRequest : [];
      const exact = arr.some((e) => e && Array.isArray(e.hooks) && e.hooks.some((h) => h && h.type === 'http' && String(h.url || '').replace(/\/$/, '') === targetUrl));
      if (exact) continue;
      if (fs.existsSync(t.file)) {
        const ts = new Date().toISOString().replace(/[:.]/g, '-');
        const bak = t.file + '.bak-claude-remote-' + ts;
        try {
          fs.copyFileSync(t.file, bak);
          if (t.distro) {
            spawnSync('wsl.exe', ['-d', t.distro, '-u', t.user, '--', 'chmod', '600', t.linuxFile + '.bak-claude-remote-' + ts], { timeout: 2500, windowsHide: true });
          }
        } catch {}
      }
      if (!settings.hooks || typeof settings.hooks !== 'object') settings.hooks = {};
      let found = false;
      const cleaned = [];
      for (const entry of arr) {
        if (!entry || typeof entry !== 'object' || !Array.isArray(entry.hooks)) { cleaned.push(entry); continue; }
        const ours = entry.hooks.filter((h) => h && h.type === 'http' && HOOK_URL_RE.test(String(h.url || '')));
        const others = entry.hooks.filter((h) => !(h && h.type === 'http' && HOOK_URL_RE.test(String(h.url || ''))));
        if (!ours.length) { cleaned.push(entry); continue; }
        if (others.length) { entry.hooks = others; cleaned.push(entry); }
        else if (!found) { cleaned.push({ ...entry, matcher: entry.matcher ?? '', hooks: [{ type: 'http', url: targetUrl, timeout: 600 }] }); found = true; }
      }
      if (!found) cleaned.push({ matcher: '', hooks: [{ type: 'http', url: targetUrl, timeout: 600 }] });
      settings.hooks.PermissionRequest = cleaned;
      writeJson(t.file, settings);
    } catch {}
  }
}

function isClaudeDesktopRunning() {
  return new Promise((resolve) => {
    if (process.platform === 'win32') {
      execFile('tasklist.exe', ['/FI', 'IMAGENAME eq Claude.exe', '/NH'], { windowsHide: true, timeout: 3000 }, (err, stdout) => {
        resolve(!err && /claude\.exe/i.test(String(stdout || '')));
      });
      return;
    }
    if (process.platform === 'darwin') {
      execFile('pgrep', ['-x', 'Claude'], { timeout: 3000 }, (err) => resolve(!err));
      return;
    }
    if (process.platform === 'linux') {
      execFile('pgrep', ['-fi', 'claude-desktop'], { timeout: 3000 }, (err) => resolve(!err));
      return;
    }
    resolve(true);
  });
}

function getHealth(port, timeoutMs = 800) {
  return new Promise((resolve) => {
    let done = false;
    const fin = (v) => { if (!done) { done = true; resolve(v); } };
    const req = http.get({ host: '127.0.0.1', port, path: '/health', timeout: timeoutMs }, (res) => {
      let s = '';
      res.setEncoding('utf8');
      res.on('data', (c) => (s += c));
      res.on('end', () => { try { const j = JSON.parse(s); fin(j && j.ok === true ? j : null); } catch { fin(null); } });
    });
    req.on('error', () => fin(null));
    req.on('timeout', () => { try { req.destroy(); } catch {} fin(null); });
  });
}

function postShutdown(port, timeoutMs = 1000) {
  return new Promise((resolve) => {
    let done = false;
    const fin = (v) => { if (!done) { done = true; resolve(v); } };
    const req = http.request({ host: '127.0.0.1', port, path: '/shutdown', method: 'POST', timeout: timeoutMs }, (res) => {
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
  // 优先用插件自身内置的 server/server.js（随插件缓存一起分发，彻底脱离代码仓库）
  const candidates = [
    path.resolve(__dirname, '..', 'server', 'server.js'),
    cfg.serverDir ? path.join(cfg.serverDir, 'server.js') : '',
    path.resolve(__dirname, '..', '..', '..', 'server', 'server.js'),
  ].filter(Boolean);
  return candidates.find((p) => { try { return fs.statSync(p).isFile(); } catch { return false; } }) || '';
}

async function main() {
  const cfg = ensureConfig();
  const port = Number(cfg.port || 8787);
  const followDesktop = cfg.followDesktop !== false;
  const forceStart = process.argv.includes('--force');

  // 跟随桌面端模式：如果当前 Claude 桌面端没有在运行（例如只开了独立终端 CLI），不拉起桥接服务
  if (followDesktop && !forceStart && !(await isClaudeDesktopRunning())) return;

  if (cfg.autoHook !== false) ensurePermissionHook(port);

  const serverJs = findServerJs(cfg);
  if (!serverJs) return;
  let diskMtime = 0;
  try { diskMtime = Math.round(fs.statSync(serverJs).mtimeMs); } catch {}

  const h = await getHealth(port);
  if (h) {
    const pathChanged = h.scriptPath && path.resolve(String(h.scriptPath)).toLowerCase() !== path.resolve(serverJs).toLowerCase();
    const mtimeChanged = diskMtime && h.scriptMtime && h.scriptMtime !== diskMtime;
    const modeChanged = followDesktop && !h.followDesktop;
    if ((!pathChanged && !mtimeChanged && !modeChanged) || h.busy || (h.clients || 0) > 0) return;
    const ok = await postShutdown(port);
    if (!ok) return;
    for (let i = 0; i < 15; i++) { await sleep(150); if (!(await getHealth(port, 300))) break; }
  }

  try { fs.mkdirSync(CONF_DIR, { recursive: true }); } catch {}
  try {
    const st = fs.statSync(LOCK_FILE);
    if (Date.now() - st.mtimeMs < 15000) {
      for (let i = 0; i < 20; i++) { await sleep(200); if (await getHealth(port)) return; }
      return;
    }
    fs.unlinkSync(LOCK_FILE);
  } catch {}
  try { fs.writeFileSync(LOCK_FILE, String(process.pid)); } catch {}
  try {
    let out = 'ignore';
    try { out = fs.openSync(LOG_FILE, 'a'); } catch {}
    const args = [serverJs, '--port', String(port), '--token', String(cfg.token || '123456')];
    if (cfg.cwd) args.push('--cwd', String(cfg.cwd));
    if (followDesktop) args.push('--follow-desktop');
    const child = spawn(process.execPath, args, {
      cwd: path.dirname(serverJs),
      detached: true,
      stdio: ['ignore', out, out],
      windowsHide: true,
      env: process.env,
    });
    child.unref();
  } catch { /* 拉起失败不影响会话 */ }
  for (let i = 0; i < 20; i++) { await sleep(200); if (await getHealth(port)) break; }
  try { fs.unlinkSync(LOCK_FILE); } catch {}
}

main().then(() => process.exit(0)).catch(() => process.exit(0));
