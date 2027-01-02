#!/usr/bin/env node
// Claude 桌面端启动监听守护（Windows）：
// - 每 3 秒检查桥接服务健康状态与 Claude.exe 进程
// - 检测到 Claude 桌面端启动且服务未运行时，自动调用 remote-bridge 插件的 ensure-server.mjs 拉起服务
// - 服务在线时直接跳过，不额外创建 tasklist 子进程
// - 若 ~/.claude/settings.json 中已禁用 remote-bridge@remote-bridge，则不拉起
// - 配合服务端的 --follow-desktop，桌面端关闭后桥接服务会自动退出
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import { execFile } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const HOME = os.homedir();
const CONF_DIR = path.join(HOME, '.claude-remote');
const CONF_FILE = path.join(CONF_DIR, 'config.json');
const PID_FILE = path.join(CONF_DIR, 'watch-desktop.pid');
const LOG_FILE = path.join(CONF_DIR, 'watch-desktop.log');
const MAX_LOG_BYTES = 1024 * 1024;
const SETTINGS_FILE = path.join(HOME, '.claude', 'settings.json');
const INSTALLED_PLUGINS_FILE = path.join(HOME, '.claude', 'plugins', 'installed_plugins.json');
const FALLBACK_ENSURE_SCRIPT = path.join(__dirname, 'ensure-server.mjs');
const PLUGIN_KEY = 'remote-bridge@remote-bridge';
const POLL_MS = 3000;
const RETRY_COOLDOWN_MS = 10000;

function readJson(file) {
  try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return null; }
}

function log(msg) {
  try {
    fs.mkdirSync(CONF_DIR, { recursive: true, mode: 0o700 });
    try {
      const st = fs.statSync(LOG_FILE);
      if (st.size > MAX_LOG_BYTES) {
        const bak = LOG_FILE + '.1';
        try { fs.unlinkSync(bak); } catch {}
        fs.renameSync(LOG_FILE, bak);
      }
    } catch {}
    const ts = new Date().toISOString().replace('T', ' ').slice(0, 19);
    fs.appendFileSync(LOG_FILE, `[${ts}] ${msg}\n`);
  } catch {}
}

function isPidAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try { process.kill(pid, 0); return true; } catch (e) { return !!(e && e.code === 'EPERM'); }
}

function acquireSingleInstance() {
  try { fs.mkdirSync(CONF_DIR, { recursive: true, mode: 0o700 }); } catch {}
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const fd = fs.openSync(PID_FILE, 'wx', 0o600);
      try { fs.writeFileSync(fd, String(process.pid)); } finally { fs.closeSync(fd); }
      break;
    } catch (e) {
      if (!e || e.code !== 'EEXIST') break;
      let existingPid = 0;
      try { existingPid = Number(fs.readFileSync(PID_FILE, 'utf8').trim()); } catch {}
      if (existingPid && existingPid !== process.pid && isPidAlive(existingPid)) {
        process.exit(0);
      }
      try { fs.unlinkSync(PID_FILE); } catch {}
    }
  }
  const cleanup = () => {
    try {
      const cur = Number(fs.readFileSync(PID_FILE, 'utf8').trim());
      if (cur === process.pid) fs.unlinkSync(PID_FILE);
    } catch {}
  };
  process.on('exit', cleanup);
  process.on('SIGINT', () => { cleanup(); process.exit(0); });
  process.on('SIGTERM', () => { cleanup(); process.exit(0); });
}

function isPluginEnabled() {
  const settings = readJson(SETTINGS_FILE);
  if (!settings || !settings.enabledPlugins) return true;
  if (settings.enabledPlugins[PLUGIN_KEY] === false) return false;
  return true;
}

function findEnsureScript(cfg) {
  const installed = readJson(INSTALLED_PLUGINS_FILE);
  const entry = installed?.plugins?.[PLUGIN_KEY]?.[0];
  const candidates = [
    entry?.installPath ? path.join(entry.installPath, 'scripts', 'ensure-server.mjs') : '',
    cfg && cfg.ensureScript ? String(cfg.ensureScript) : '',
    FALLBACK_ENSURE_SCRIPT,
  ].filter(Boolean);
  return candidates.find((p) => { try { return fs.statSync(p).isFile(); } catch { return false; } }) || '';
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
      res.on('end', () => {
        try { const j = JSON.parse(s); fin(j && j.ok === true ? j : null); } catch { fin(null); }
      });
    });
    req.on('error', () => fin(null));
    req.on('timeout', () => { try { req.destroy(); } catch {} fin(null); });
  });
}

function isClaudeDesktopRunning() {
  return new Promise((resolve) => {
    if (process.platform === 'win32') {
      execFile('tasklist.exe', ['/FI', 'IMAGENAME eq Claude.exe', '/NH'], { windowsHide: true, timeout: 3000 }, (err, stdout) => {
        resolve(!err && /claude\.exe/i.test(String(stdout || '')));
      });
      return;
    }
    resolve(false);
  });
}

function runEnsureServer(scriptPath) {
  return new Promise((resolve) => {
    execFile(process.execPath, [scriptPath, 'DesktopStart'], { windowsHide: true, timeout: 25000 }, (err) => {
      if (err) log(`ensure-server failed: ${err.message}`);
      else log(`ensure-server invoked: ${scriptPath}`);
      resolve(!err);
    });
  });
}

acquireSingleInstance();
log(`watcher started (pid=${process.pid})`);

let ticking = false;
let lastAttemptAt = 0;

async function tick() {
  if (ticking) return;
  ticking = true;
  try {
    const cfg = readJson(CONF_FILE) || {};
    const port = Number(cfg.port || 8787);

    if (await getHealth(port, cfg.hookSecret || '')) return;
    if (!isPluginEnabled()) return;
    if (!(await isClaudeDesktopRunning())) return;

    const now = Date.now();
    if (now - lastAttemptAt < RETRY_COOLDOWN_MS) return;
    lastAttemptAt = now;

    const scriptPath = findEnsureScript(cfg);
    if (!scriptPath) {
      log('ensure-server.mjs not found');
      return;
    }
    log(`Claude.exe detected & port ${port} down -> starting bridge`);
    await runEnsureServer(scriptPath);
  } catch (err) {
    log(`tick error: ${err?.message || err}`);
  } finally {
    ticking = false;
  }
}

tick();
setInterval(tick, POLL_MS);
