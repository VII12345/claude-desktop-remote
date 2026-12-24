#!/usr/bin/env node
// Claude 远程控制 · 一键安装（Windows / Linux / macOS 通用）
// 做三件事：
//   1. 写配置 ~/.claude-remote/config.json（端口 / 访问令牌 / 默认目录）
//   2. 注册并启用插件 remote-bridge（marketplace 来自本仓库 plugin/ 目录）——它带一个 SessionStart hook，
//      每次 Claude 桌面端 / CLI 启动会话都会检查并自动拉起桥接服务（server.js），无需手动开服务
//   3. 往用户设置 ~/.claude/settings.json 的 hooks.PermissionRequest 里幂等地追加一个 HTTP hook
//      （http://127.0.0.1:<端口>/hook/permission）——桌面端原会话弹审批/提问/计划确认时转发给手机。
//      已有其它 hook（如 Clawd on Desk 的 23333 端口条目）原样保留，只增删自己的那一条。
//
// 用法: node plugin/install.mjs [--port 8787] [--token 123456] [--cwd <默认新会话目录>] [--uninstall]
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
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
const HOOK_URL_RE = /^http:\/\/127\.0\.0\.1:\d+\/hook\/permission\/?$/;

const argv = process.argv.slice(2);
function arg(name, def) { const i = argv.indexOf('--' + name); return i >= 0 && argv[i + 1] ? argv[i + 1] : def; }
const UNINSTALL = argv.includes('--uninstall');

function log(...a) { console.log('[claude-remote]', ...a); }

function readJson(file) { try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return null; } }
function writeJson(file, obj) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(obj, null, 2) + '\n');
}

// ---------- 1. 配置 ----------
function writeConfig() {
  const prev = readJson(CONF_FILE) || {};
  const port = Number(arg('port', process.env.CLAUDE_REMOTE_PORT || prev.port || 8787));
  const token = String(arg('token', process.env.CLAUDE_REMOTE_TOKEN || prev.token || Math.floor(100000 + Math.random() * 900000)));
  const cwd = arg('cwd', process.env.CLAUDE_REMOTE_CWD || prev.cwd || REPO);
  const cfg = { ...prev, port, token, cwd, serverDir: path.join(REPO, 'server') };
  writeJson(CONF_FILE, cfg);
  log('配置已写入', CONF_FILE, '→ 端口', port, '目录', cwd);
  return cfg;
}

// ---------- 2. 插件（marketplace + install） ----------
function runClaude(args) {
  const bin = process.env.CLAUDE_BIN || 'claude';
  const r = spawnSync(bin, args, { encoding: 'utf8', shell: process.platform === 'win32', timeout: 120000, windowsHide: true });
  return { code: r.status, out: ((r.stdout || '') + (r.stderr || '')).trim(), err: r.error };
}

function pluginInstalled() {
  const r = runClaude(['plugin', 'list', '--json']);
  if (r.code !== 0) return null;
  try {
    const list = JSON.parse(r.out.slice(r.out.indexOf('[')));
    return list.some((p) => p && typeof p.id === 'string' && p.id.startsWith(PLUGIN_NAME + '@'));
  } catch { return null; }
}

function installPlugin() {
  let r = runClaude(['plugin', 'marketplace', 'add', PLUGIN_DIR]);
  if (r.err) { log('无法运行 claude 命令：', r.err.message); return false; }
  if (r.code !== 0 && !/already|exists|已/i.test(r.out)) log('marketplace add:', r.out.split('\n').slice(-2).join(' | '));
  r = runClaude(['plugin', 'install', `${PLUGIN_NAME}@${MARKETPLACE_NAME}`, '-y']);
  if (r.code !== 0) {
    // 已安装时再 install 可能报错；用 list 确认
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
function backupSettings() {
  try {
    if (!fs.existsSync(SETTINGS)) return '';
    const bak = SETTINGS + '.bak-claude-remote-' + new Date().toISOString().replace(/[:.]/g, '-');
    fs.copyFileSync(SETTINGS, bak);
    return bak;
  } catch { return ''; }
}

function installHook(port) {
  const settings = readJson(SETTINGS) || {};
  if (!settings.hooks || typeof settings.hooks !== 'object') settings.hooks = {};
  const arr = Array.isArray(settings.hooks.PermissionRequest) ? settings.hooks.PermissionRequest : [];
  const url = `http://127.0.0.1:${port}/hook/permission`;
  let found = false;
  const cleaned = [];
  for (const entry of arr) {
    if (!entry || typeof entry !== 'object' || !Array.isArray(entry.hooks)) { cleaned.push(entry); continue; }
    const ours = entry.hooks.filter((h) => h && h.type === 'http' && HOOK_URL_RE.test(String(h.url || '')));
    const others = entry.hooks.filter((h) => !(h && h.type === 'http' && HOOK_URL_RE.test(String(h.url || ''))));
    if (!ours.length) { cleaned.push(entry); continue; }
    if (others.length) { entry.hooks = others; cleaned.push(entry); } // 该条目里还混着别人的 hook（不会出现于 Clawd，但保险）
    else if (!found) { cleaned.push({ ...entry, matcher: entry.matcher ?? '', hooks: [{ type: 'http', url, timeout: 600 }] }); found = true; }
  }
  if (!found) cleaned.push({ matcher: '', hooks: [{ type: 'http', url, timeout: 600 }] });
  settings.hooks.PermissionRequest = cleaned;
  const bak = backupSettings();
  writeJson(SETTINGS, settings);
  log('已写入 PermissionRequest hook →', url, bak ? `（原设置备份: ${path.basename(bak)}）` : '');
}

function removeHook() {
  const settings = readJson(SETTINGS);
  if (!settings || !settings.hooks || !Array.isArray(settings.hooks.PermissionRequest)) return;
  const before = settings.hooks.PermissionRequest.length;
  const arr = [];
  for (const entry of settings.hooks.PermissionRequest) {
    if (!entry || typeof entry !== 'object' || !Array.isArray(entry.hooks)) { arr.push(entry); continue; }
    const kept = entry.hooks.filter((h) => !(h && h.type === 'http' && HOOK_URL_RE.test(String(h.url || ''))));
    if (kept.length === entry.hooks.length) arr.push(entry);
    else if (kept.length) arr.push({ ...entry, hooks: kept });
  }
  settings.hooks.PermissionRequest = arr;
  if (arr.length === 0) delete settings.hooks.PermissionRequest;
  if (arr.length !== before) { const bak = backupSettings(); writeJson(SETTINGS, settings); log('已移除 PermissionRequest hook', bak ? `（备份: ${path.basename(bak)}）` : ''); }
}

function status(cfg) {
  const settings = readJson(SETTINGS) || {};
  const arr = (settings.hooks && settings.hooks.PermissionRequest) || [];
  const ours = arr.some((e) => e && Array.isArray(e.hooks) && e.hooks.some((h) => h && h.type === 'http' && HOOK_URL_RE.test(String(h.url || ''))));
  const inst = pluginInstalled();
  log('配置:', CONF_FILE, '| 端口', cfg.port);
  log('插件', `${PLUGIN_NAME}@${MARKETPLACE_NAME}`, ':', inst ? '已启用' : '未启用');
  log('PermissionRequest hook:', ours ? '已安装' : '未安装');
  log('下一步：重启 Claude 桌面端（或新开一个会话）后生效；手机端连接 ws://<本机IP>:' + cfg.port + '/ws');
}

if (UNINSTALL) {
  removeHook();
  uninstallPlugin();
  log('已卸载（配置 ' + CONF_FILE + ' 保留，可手动删除）。');
  process.exit(0);
}

if (!fs.existsSync(PLUGIN_DIR) || !fs.existsSync(path.join(PLUGIN_DIR, '.claude-plugin', 'marketplace.json'))) {
  console.error('[claude-remote] 找不到插件目录:', PLUGIN_DIR);
  process.exit(1);
}
const cfg = writeConfig();
installPlugin();
installHook(cfg.port);
status(cfg);
