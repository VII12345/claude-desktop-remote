#!/usr/bin/env node
// Claude 远程控制 · 一键安装（Windows / Linux / macOS 通用）
// 做三件事：
//   1. 写配置 ~/.claude-remote/config.json（默认本机 + Tailscale；可用 --lan 开启局域网；自动生成高强度随机令牌与 hookSecret）
//   2. 注册并启用插件 remote-bridge（marketplace 来自本仓库 plugin/ 目录）
//   3. 往用户设置 ~/.claude/settings.json（及运行中的 WSL）幂等地追加/更新自己的 PermissionRequest HTTP hook
//      （带 app=claude-remote 与随机 hookSecret，绝不误删其它工具的 localhost hook）
//
// 用法: node plugin/install.mjs [--port 8787] [--host auto|127.0.0.1|0.0.0.0|<IP>] [--lan|--no-lan] [--token <令牌>] [--cwd <默认目录>] [--follow-desktop|--no-follow-desktop] [--no-autostart] [--uninstall]
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import crypto from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(__dirname, '..');
const PLUGIN_DIR = path.join(__dirname, '..', 'plugin'); // 仓库 plugin/（marketplace 根）
const CONF_DIR = path.join(os.homedir(), '.claude-remote');
const CONF_FILE = path.join(CONF_DIR, 'config.json');
const CLAUDE_DIR = path.join(os.homedir(), '.claude');
const SETTINGS = path.join(CLAUDE_DIR, 'settings.json');
const PLUGIN_NAME = 'remote-bridge';
const MARKETPLACE_NAME = 'remote-bridge';
const WATCH_SRC = path.join(PLUGIN_DIR, PLUGIN_NAME, 'scripts', 'watch-desktop.mjs');
const WATCH_DEST = path.join(CONF_DIR, 'watch-desktop.mjs');
const ENSURE_SRC = path.join(PLUGIN_DIR, PLUGIN_NAME, 'scripts', 'ensure-server.mjs');
const STARTUP_VBS_NAME = 'claude-remote-watch.vbs';
const IS_WIN = process.platform === 'win32';

const argv = process.argv.slice(2);
function arg(name, def) { const i = argv.indexOf('--' + name); return i >= 0 && argv[i + 1] ? argv[i + 1] : def; }
const UNINSTALL = argv.includes('--uninstall');

function log(...a) { console.log('[claude-remote]', ...a); }
function genSecret() { return crypto.randomBytes(24).toString('base64url'); }
function tokenHashOf(t) { return crypto.createHash('sha256').update(String(t || '')).digest('hex').slice(0, 16); }

/** 严格读取 JSON：区分文件不存在（missing）与解析失败（ok:false），绝不把损坏文件当成空对象覆盖清空。 */
function readJsonStrict(file) {
  let raw;
  try { raw = fs.readFileSync(file, 'utf8'); }
  catch (e) {
    if (e && e.code === 'ENOENT') return { ok: true, missing: true, data: null };
    return { ok: false, missing: false, error: e.message || String(e) };
  }
  try {
    const data = JSON.parse(raw);
    if (!data || typeof data !== 'object' || Array.isArray(data)) {
      return { ok: false, missing: false, error: 'JSON 根节点不是对象' };
    }
    return { ok: true, missing: false, data };
  } catch (e) {
    return { ok: false, missing: false, error: e.message || String(e) };
  }
}

function writeJsonAtomic(file, obj, { dirMode = 0o700, fileMode = 0o600 } = {}) {
  const dir = path.dirname(file);
  fs.mkdirSync(dir, { recursive: true, mode: dirMode });
  if (!IS_WIN) { try { fs.chmodSync(dir, dirMode); } catch {} }
  const tmp = file + '.' + process.pid + '.' + Date.now() + '.tmp';
  const content = JSON.stringify(obj, null, 2) + '\n';
  fs.writeFileSync(tmp, content, { encoding: 'utf8', mode: fileMode });
  if (!IS_WIN) { try { fs.chmodSync(tmp, fileMode); } catch {} }
  fs.renameSync(tmp, file);
}

function pruneBackups(file, keep = 5) {
  try {
    const dir = path.dirname(file);
    const prefix = path.basename(file) + '.bak-claude-remote-';
    const baks = fs.readdirSync(dir)
      .filter((n) => n.startsWith(prefix))
      .map((n) => {
        const full = path.join(dir, n);
        let m = 0; try { m = fs.statSync(full).mtimeMs; } catch {}
        return { full, m };
      })
      .sort((a, b) => b.m - a.m);
    for (const old of baks.slice(keep)) { try { fs.unlinkSync(old.full); } catch {} }
  } catch {}
}

// ---------- 1. 配置 ----------
function writeConfig() {
  const res = readJsonStrict(CONF_FILE);
  if (!res.ok) {
    log('错误：无法解析现有配置', CONF_FILE, '→', res.error, '（已中止写入，避免覆盖）');
    process.exit(1);
  }
  const prev = res.data || {};
  const rawPort = Number(arg('port', process.env.CLAUDE_REMOTE_PORT || prev.port || 8787));
  const port = (Number.isInteger(rawPort) && rawPort >= 1 && rawPort <= 65535) ? rawPort : 8787;
  const host = String(arg('host', process.env.CLAUDE_REMOTE_HOST || prev.host || 'auto')).trim() || 'auto';
  const allowLan = argv.includes('--lan')
    ? true
    : argv.includes('--no-lan')
      ? false
      : (process.env.CLAUDE_REMOTE_LAN != null ? /^(1|true|yes)$/i.test(String(process.env.CLAUDE_REMOTE_LAN)) : Boolean(prev.allowLan));
  const hadToken = Boolean(prev.token);
  const token = String(arg('token', process.env.CLAUDE_REMOTE_TOKEN || prev.token || genSecret()));
  const hookSecret = String(arg('hook-secret', process.env.CLAUDE_REMOTE_HOOK_SECRET || prev.hookSecret || genSecret()));
  const cwd = arg('cwd', process.env.CLAUDE_REMOTE_CWD || prev.cwd || REPO);
  const followDesktop = argv.includes('--no-follow-desktop')
    ? false
    : argv.includes('--follow-desktop')
      ? true
      : (typeof prev.followDesktop === 'boolean' ? prev.followDesktop : true);

  const cfg = {
    ...prev,
    host,
    allowLan,
    port,
    token,
    hookSecret,
    cwd,
    followDesktop,
    ensureScript: fs.existsSync(ENSURE_SRC) ? ENSURE_SRC : (prev.ensureScript || ''),
  };
  delete cfg.serverDir; // 服务端已内置在插件目录内，不再依赖外部代码仓库路径
  writeJsonAtomic(CONF_FILE, cfg, { dirMode: 0o700, fileMode: 0o600 });
  const bindDesc = (host === '0.0.0.0' || host === 'lan' || allowLan) ? '本机 + Tailscale + 局域网' : `本机 + Tailscale (${host})`;
  log('配置已写入', CONF_FILE, '→ 端口', port, '| 监听', bindDesc, '| 目录', cwd, followDesktop ? '（随桌面端自动启停）' : '');
  if (!hadToken) log('已生成高强度随机访问令牌（完整内容请查看 ~/.claude-remote/config.json，指纹:', tokenHashOf(token) + '）');
  return cfg;
}

// ---------- 2. 插件（marketplace + install，Windows 不使用 shell:true） ----------
function resolveClaudeLaunch(bin) {
  let resolved = bin;
  if (!path.isAbsolute(bin) && !bin.includes('/') && !bin.includes('\\')) {
    const dirs = String(process.env.PATH || '').split(path.delimiter).filter(Boolean);
    if (IS_WIN) {
      const exts = /\.(exe|cmd|bat)$/i.test(bin) ? [''] : ['.exe', '.cmd', '.bat'];
      outer: for (const d of dirs) {
        for (const ext of exts) {
          const p = path.join(d, bin + ext);
          try { if (fs.statSync(p).isFile()) { resolved = p; break outer; } } catch {}
        }
      }
    } else {
      dirs.push(path.join(os.homedir(), '.local', 'bin'), '/usr/local/bin', '/usr/bin', path.join(os.homedir(), '.npm-global', 'bin'));
      for (const d of dirs) {
        const p = path.join(d, bin);
        try { fs.accessSync(p, fs.constants.X_OK); resolved = p; break; } catch {}
      }
    }
  }
  if (IS_WIN && /\.(cmd|bat)$/i.test(resolved)) {
    try {
      const txt = fs.readFileSync(resolved, 'utf8');
      const dir = path.dirname(resolved);
      const exeM = /"%~?dp0%\\([^"\r\n]+\.exe)"/i.exec(txt);
      if (exeM) { const t = path.resolve(dir, exeM[1]); if (fs.existsSync(t)) return { cmd: t, prefix: [] }; }
      const jsM = /"%~?dp0%\\([^"\r\n]+\.(?:m?js|cjs))"/i.exec(txt);
      if (jsM) { const t = path.resolve(dir, jsM[1]); if (fs.existsSync(t)) return { cmd: process.execPath, prefix: [t] }; }
    } catch {}
  }
  return { cmd: resolved, prefix: [] };
}

function runClaude(args) {
  const launch = resolveClaudeLaunch(process.env.CLAUDE_BIN || 'claude');
  const r = spawnSync(launch.cmd, [...launch.prefix, ...args], { encoding: 'utf8', shell: false, timeout: 120000, windowsHide: true });
  return { code: r.status, out: ((r.stdout || '') + (r.stderr || '')).trim(), err: r.error };
}

function pluginInstalled() {
  const r = runClaude(['plugin', 'list', '--json']);
  if (r.code !== 0) return null;
  try {
    const idx = r.out.indexOf('[');
    if (idx < 0) return null;
    const list = JSON.parse(r.out.slice(idx));
    return list.some((p) => p && typeof p.id === 'string' && p.id.startsWith(PLUGIN_NAME + '@'));
  } catch { return null; }
}

function installPlugin() {
  let r = runClaude(['plugin', 'marketplace', 'add', PLUGIN_DIR]);
  if (r.err) { log('无法运行 claude 命令：', r.err.message); return false; }
  if (r.code !== 0 && !/already|exists|已/i.test(r.out)) log('marketplace add:', r.out.split('\n').slice(-2).join(' | '));
  // 若已安装旧版，先更新 marketplace 索引；因为同版本号直接 install 会被 CLI 当成无操作跳过缓存刷新，
  // 所以在 marketplace update 成功后显式卸载再安装，确保插件缓存更新为最新文件。
  if (pluginInstalled()) {
    const upd = runClaude(['plugin', 'marketplace', 'update', MARKETPLACE_NAME]);
    if (upd.code !== 0) {
      log('marketplace update 失败，已中止重装以保留现有插件:', upd.out.split('\n').slice(-2).join(' | '));
      return false;
    }
    runClaude(['plugin', 'uninstall', `${PLUGIN_NAME}@${MARKETPLACE_NAME}`]);
  }
  r = runClaude(['plugin', 'install', `${PLUGIN_NAME}@${MARKETPLACE_NAME}`, '-y']);
  if (r.code !== 0) {
    if (pluginInstalled()) { log('插件已安装并启用'); return true; }
    log('plugin install 失败:', r.out.split('\n').slice(-3).join(' | '));
    return false;
  }
  const ok = pluginInstalled();
  log(ok === null ? '插件安装命令已执行' : '插件已安装并启用:', `${PLUGIN_NAME}@${MARKETPLACE_NAME}`);
  return ok !== false;
}

function uninstallPlugin() {
  const r = runClaude(['plugin', 'uninstall', `${PLUGIN_NAME}@${MARKETPLACE_NAME}`]);
  log('卸载插件:', r.code === 0 ? '完成' : (r.out.split('\n').slice(-2).join(' | ') || '无输出'));
  runClaude(['plugin', 'marketplace', 'remove', MARKETPLACE_NAME]);
}

// ---------- 3. PermissionRequest hook（只增删自己那一条） ----------
function wslSettingsTargets() {
  if (!IS_WIN || argv.includes('--no-wsl')) return [];
  const targets = [];
  try {
    const r = spawnSync('wsl.exe', ['-l', '--running', '-q'], { timeout: 4000, windowsHide: true });
    const out = r && r.stdout ? r.stdout.toString('utf16le').replace(/\u0000/g, '') : '';
    for (const distro of out.split(/\r?\n/).map((s) => s.trim()).filter(Boolean)) {
      if (/^docker-desktop/i.test(distro)) continue;
      const base = '//wsl.localhost/' + distro;
      let users = [];
      try { users = fs.readdirSync(base + '/home'); } catch { continue; }
      const homes = users.map((u) => ({ user: u, home: '/home/' + u })).concat([{ user: 'root', home: '/root' }]);
      for (const h of homes) {
        try { if (!fs.statSync(base + h.home + '/.claude').isDirectory()) continue; } catch { continue; }
        targets.push({ label: `WSL ${distro} (${h.user})`, file: base + h.home + '/.claude/settings.json', distro, user: h.user, linuxFile: h.home + '/.claude/settings.json' });
      }
    }
  } catch { /* 没有 WSL 或 wsl.exe 不可用 */ }
  return targets;
}

function chmodWslFile(target, linuxPath) {
  if (!target || !target.distro) return;
  try {
    spawnSync('wsl.exe', ['-d', target.distro, '-u', target.user, '--', 'chmod', '600', linuxPath], { timeout: 4000, windowsHide: true });
  } catch {}
}

function backupSettings(file, target) {
  try {
    if (!fs.existsSync(file)) return '';
    const ts = new Date().toISOString().replace(/[:.]/g, '-');
    const bak = file + '.bak-claude-remote-' + ts;
    fs.copyFileSync(file, bak);
    if (!IS_WIN) { try { fs.chmodSync(bak, 0o600); } catch {} }
    if (target && target.distro) chmodWslFile(target, target.linuxFile + '.bak-claude-remote-' + ts);
    pruneBackups(file, 5);
    return bak;
  } catch { return ''; }
}

/** 仅识别属于本插件的 hook（匹配 app=claude-remote 标识，或旧版同端口 /hook/permission），不碰其它工具的本地 hook。 */
function isOurHookUrl(rawUrl, port) {
  try {
    const u = new URL(String(rawUrl || ''));
    if (u.protocol !== 'http:' || u.hostname !== '127.0.0.1') return false;
    if (u.pathname.replace(/\/$/, '') !== '/hook/permission') return false;
    if (u.searchParams.get('app') === 'claude-remote') return true;
    return port != null && Number(u.port || 80) === Number(port);
  } catch { return false; }
}

function buildHookUrl(port, hookSecret) {
  const qs = hookSecret ? `?app=claude-remote&s=${encodeURIComponent(hookSecret)}` : '?app=claude-remote';
  return `http://127.0.0.1:${port}/hook/permission${qs}`;
}

function mergeHook(settings, port, hookSecret) {
  if (!settings.hooks || typeof settings.hooks !== 'object') settings.hooks = {};
  const arr = Array.isArray(settings.hooks.PermissionRequest) ? settings.hooks.PermissionRequest : [];
  const url = buildHookUrl(port, hookSecret);
  let found = false;
  const cleaned = [];
  for (const entry of arr) {
    if (!entry || typeof entry !== 'object' || !Array.isArray(entry.hooks)) { cleaned.push(entry); continue; }
    const ours = entry.hooks.filter((h) => h && h.type === 'http' && isOurHookUrl(h.url, port));
    const others = entry.hooks.filter((h) => !(h && h.type === 'http' && isOurHookUrl(h.url, port)));
    if (!ours.length) { cleaned.push(entry); continue; }
    if (others.length) { cleaned.push({ ...entry, hooks: others }); }
    else if (!found) { cleaned.push({ ...entry, matcher: entry.matcher ?? '', hooks: [{ type: 'http', url, timeout: 600 }] }); found = true; }
  }
  if (!found) cleaned.push({ matcher: '', hooks: [{ type: 'http', url, timeout: 600 }] });
  settings.hooks.PermissionRequest = cleaned;
  return url;
}

function hasOurs(file, port) {
  const res = readJsonStrict(file);
  if (!res.ok || !res.data) return false;
  const arr = (res.data.hooks && Array.isArray(res.data.hooks.PermissionRequest)) ? res.data.hooks.PermissionRequest : [];
  return arr.some((e) => e && Array.isArray(e.hooks) && e.hooks.some((h) => h && h.type === 'http' && isOurHookUrl(h.url, port)));
}

function installHook(port, hookSecret) {
  let allOk = true;
  const targets = [{ label: '本机', file: SETTINGS }, ...wslSettingsTargets()];
  for (const t of targets) {
    const res = readJsonStrict(t.file);
    if (!res.ok) {
      log(`跳过 [${t.label}]：settings.json 解析失败（${res.error}），为保护原配置未改动`);
      allOk = false;
      continue;
    }
    const settings = res.data || {};
    mergeHook(settings, port, hookSecret);
    const bak = backupSettings(t.file, t);
    try {
      writeJsonAtomic(t.file, settings, { dirMode: 0o700, fileMode: 0o600 });
      if (t.distro) chmodWslFile(t, t.linuxFile);
      log(`已写入 PermissionRequest hook [${t.label}] → 127.0.0.1:${port}/hook/permission`, bak ? `（原设置备份: ${path.basename(bak)}）` : '');
    } catch (e) {
      log(`写入 [${t.label}] 失败:`, e.message);
      allOk = false;
    }
  }
  return allOk;
}

function removeHook(port) {
  for (const t of [{ label: '本机', file: SETTINGS }, ...wslSettingsTargets()]) {
    const res = readJsonStrict(t.file);
    if (!res.ok || !res.data || !res.data.hooks || !Array.isArray(res.data.hooks.PermissionRequest)) continue;
    const settings = res.data;
    let changed = false;
    const arr = [];
    for (const entry of settings.hooks.PermissionRequest) {
      if (!entry || typeof entry !== 'object' || !Array.isArray(entry.hooks)) { arr.push(entry); continue; }
      const kept = entry.hooks.filter((h) => !(h && h.type === 'http' && isOurHookUrl(h.url, port)));
      if (kept.length !== entry.hooks.length) changed = true;
      if (kept.length) arr.push({ ...entry, hooks: kept });
    }
    if (!changed) continue;
    settings.hooks.PermissionRequest = arr;
    if (arr.length === 0) delete settings.hooks.PermissionRequest;
    const bak = backupSettings(t.file, t);
    writeJsonAtomic(t.file, settings, { dirMode: 0o700, fileMode: 0o600 });
    if (t.distro) chmodWslFile(t, t.linuxFile);
    log(`已移除 PermissionRequest hook [${t.label}]`, bak ? `（备份: ${path.basename(bak)}）` : '');
  }
}

function startupVbsPath() {
  if (!IS_WIN || !process.env.APPDATA) return '';
  return path.join(process.env.APPDATA, 'Microsoft', 'Windows', 'Start Menu', 'Programs', 'Startup', STARTUP_VBS_NAME);
}

function vbsEscape(s) { return String(s).replace(/"/g, '""'); }

function installStartup(cfg) {
  const vbs = startupVbsPath();
  if (!vbs) return true;
  if (argv.includes('--no-autostart') || cfg.followDesktop === false) {
    removeStartup();
    return true;
  }
  if (!fs.existsSync(WATCH_SRC)) {
    log('未找到桌面端监听脚本:', WATCH_SRC);
    return false;
  }
  try {
    fs.mkdirSync(CONF_DIR, { recursive: true, mode: 0o700 });
    fs.copyFileSync(WATCH_SRC, WATCH_DEST);
    fs.mkdirSync(path.dirname(vbs), { recursive: true });
    const content = [
      'Set WshShell = CreateObject("WScript.Shell")',
      `WshShell.Run """${vbsEscape(process.execPath)}"" ""${vbsEscape(WATCH_DEST)}""", 0, False`,
      '',
    ].join('\r\n');
    // UTF-16LE + BOM：避免 Windows Script Host 在中文用户名路径下按 ANSI 错误解码
    fs.writeFileSync(vbs, Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from(content, 'utf16le')]));
    log('已注册 Windows 开机自启监听:', vbs, '→', WATCH_DEST);
    return true;
  } catch (err) {
    log('注册开机自启失败:', err.message);
    return false;
  }
}

function removeStartup() {
  const vbs = startupVbsPath();
  if (!vbs) return;
  try {
    if (fs.existsSync(vbs)) {
      fs.unlinkSync(vbs);
      log('已移除 Windows 开机自启:', vbs);
    }
  } catch (err) {
    log('移除开机自启失败:', err.message);
  }
}

function status(cfg) {
  const inst = pluginInstalled();
  const vbs = startupVbsPath();
  log('配置:', CONF_FILE, '| 端口', cfg.port, '| 监听', cfg.allowLan ? '本机 + Tailscale + 局域网' : `本机 + Tailscale (${cfg.host})`);
  log('插件', `${PLUGIN_NAME}@${MARKETPLACE_NAME}`, ':', inst ? '已启用' : '未启用');
  log('PermissionRequest hook [本机]:', hasOurs(SETTINGS, cfg.port) ? '已安装' : '未安装');
  for (const t of wslSettingsTargets()) log(`PermissionRequest hook [${t.label}]:`, hasOurs(t.file, cfg.port) ? '已安装' : '未安装');
  if (vbs) log('Windows 开机自启监听:', fs.existsSync(vbs) ? '已注册' : '未注册');
  log('下一步：重启 Claude 桌面端（或新开一个会话）后生效；手机端连接地址见 server 启动日志');
}

function stopRunningBridge(port, hookSecret) {
  return new Promise((resolve) => {
    const headers = hookSecret ? { 'X-Hook-Secret': hookSecret } : {};
    const req = http.request({ host: '127.0.0.1', port, path: '/shutdown', method: 'POST', headers, timeout: 1200 }, (res) => {
      res.resume();
      res.on('end', () => resolve(res.statusCode === 200));
    });
    req.on('error', () => resolve(false));
    req.on('timeout', () => { try { req.destroy(); } catch {} resolve(false); });
    req.end();
  });
}

function isBridgeAlive(port) {
  return new Promise((resolve) => {
    const req = http.get({ host: '127.0.0.1', port, path: '/health', timeout: 500 }, (res) => {
      res.resume();
      res.on('end', () => resolve(res.statusCode === 200));
    });
    req.on('error', () => resolve(false));
    req.on('timeout', () => { try { req.destroy(); } catch {} resolve(false); });
  });
}

async function stopBridgeBeforeInstall(cfg) {
  if (!(await isBridgeAlive(cfg.port))) return;
  log('检测到正在运行的旧桥接服务，正在先停止以释放插件缓存目录占用…');
  await stopRunningBridge(cfg.port, cfg.hookSecret);
  for (let i = 0; i < 20; i++) {
    await new Promise((r) => setTimeout(r, 150));
    if (!(await isBridgeAlive(cfg.port))) return;
  }
}

async function main() {
  if (UNINSTALL) {
    const curCfg = readJsonStrict(CONF_FILE);
    const curPort = curCfg.ok && curCfg.data && curCfg.data.port ? curCfg.data.port : 8787;
    const curSecret = curCfg.ok && curCfg.data && curCfg.data.hookSecret ? curCfg.data.hookSecret : '';
    await stopBridgeBeforeInstall({ port: curPort, hookSecret: curSecret });
    removeStartup();
    removeHook(curPort);
    uninstallPlugin();
    log('已卸载（配置 ' + CONF_FILE + ' 保留，可手动删除）。');
    process.exit(0);
  }

  if (!fs.existsSync(PLUGIN_DIR) || !fs.existsSync(path.join(PLUGIN_DIR, '.claude-plugin', 'marketplace.json'))) {
    console.error('[claude-remote] 找不到插件目录:', PLUGIN_DIR);
    process.exit(1);
  }
  const cfg = writeConfig();
  await stopBridgeBeforeInstall(cfg);
  const okPlugin = installPlugin();
  const okHook = installHook(cfg.port, cfg.hookSecret);
  const okStartup = installStartup(cfg);
  status(cfg);
  if (!okPlugin || !okHook || !okStartup) process.exitCode = 1;
}

main().catch((e) => { console.error('[claude-remote] 安装出错:', e && e.message ? e.message : e); process.exit(1); });
