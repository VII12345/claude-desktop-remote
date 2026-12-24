#!/usr/bin/env node
// Claude 远程控制 · SessionStart hook：确保桥接服务（server.js）正在运行。
// 桌面端/终端每开一个 Claude Code 会话都会触发一次：服务已在跑就立即退出；没跑就在后台拉起（脱离父进程）。
// 配置来自 ~/.claude-remote/config.json：{ "port": 8787, "token": "...", "cwd": "默认新会话目录", "serverDir": "server 目录" }
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const CONF_DIR = path.join(os.homedir(), '.claude-remote');
const CONF_FILE = path.join(CONF_DIR, 'config.json');
const LOG_FILE = path.join(CONF_DIR, 'server.log');
const LOCK_FILE = path.join(CONF_DIR, 'spawn.lock');

function readConfig() {
  try { return JSON.parse(fs.readFileSync(CONF_FILE, 'utf8')); } catch { return null; }
}

function healthy(port, timeoutMs = 800) {
  return new Promise((resolve) => {
    let done = false;
    const fin = (v) => { if (!done) { done = true; resolve(v); } };
    const req = http.get({ host: '127.0.0.1', port, path: '/health', timeout: timeoutMs }, (res) => {
      let s = '';
      res.setEncoding('utf8');
      res.on('data', (c) => (s += c));
      res.on('end', () => { try { const j = JSON.parse(s); fin(!!j && j.ok === true); } catch { fin(false); } });
    });
    req.on('error', () => fin(false));
    req.on('timeout', () => { try { req.destroy(); } catch {} fin(false); });
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function main() {
  const cfg = readConfig();
  if (!cfg || !cfg.port) return; // 未安装配置：什么都不做
  const port = Number(cfg.port);
  if (await healthy(port)) return; // 已在运行

  // 找 server.js：配置里的 serverDir 优先；否则按插件目录相对位置找仓库里的 server/
  const candidates = [];
  if (cfg.serverDir) candidates.push(path.join(cfg.serverDir, 'server.js'));
  candidates.push(path.resolve(__dirname, '..', '..', '..', 'server', 'server.js')); // plugin/claude-remote/scripts -> repo/server
  candidates.push(path.resolve(__dirname, '..', '..', 'server', 'server.js'));
  const serverJs = candidates.find((p) => { try { return fs.statSync(p).isFile(); } catch { return false; } });
  if (!serverJs) return;

  try { fs.mkdirSync(CONF_DIR, { recursive: true }); } catch {}
  // 轻量互斥：多个会话同时启动时只让一个去 spawn
  try {
    const st = fs.statSync(LOCK_FILE);
    if (Date.now() - st.mtimeMs < 15000) { // 别人刚锁上，等它就绪
      for (let i = 0; i < 20; i++) { await sleep(200); if (await healthy(port)) return; }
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
    const child = spawn(process.execPath, args, {
      cwd: path.dirname(serverJs),
      detached: true,
      stdio: ['ignore', out, out],
      windowsHide: true,
      env: process.env,
    });
    child.unref();
  } catch { /* 拉起失败不影响会话 */ }
  // 等服务就绪（最多 ~4 秒），让紧接着打开手机的连接能直接连上
  for (let i = 0; i < 20; i++) { await sleep(200); if (await healthy(port)) break; }
  try { fs.unlinkSync(LOCK_FILE); } catch {}
}

main().then(() => process.exit(0)).catch(() => process.exit(0));
