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
import { StringDecoder } from 'node:string_decoder';
import { spawn, spawnSync, execFile } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { WebSocketServer } from './vendor/ws/wrapper.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const IS_WIN = process.platform === 'win32';
const SAFE_MODEL_RE = /^[A-Za-z0-9._:\-\/\[\]@+]{1,120}$/;

// ---------- 参数与配置 ----------
const argv = process.argv.slice(2);
function arg(name, def) {
  const i = argv.indexOf('--' + name);
  return i >= 0 && argv[i + 1] ? argv[i + 1] : def;
}
function loadServerConfig() {
  if (argv.includes('--no-config')) return {};
  const cfgPath = arg('config', process.env.CLAUDE_REMOTE_CONFIG || path.join(os.homedir(), '.claude-remote', 'config.json'));
  try {
    const j = JSON.parse(fs.readFileSync(cfgPath, 'utf8'));
    return (j && typeof j === 'object' && !Array.isArray(j)) ? j : {};
  } catch { return {}; }
}
const FILE_CFG = loadServerConfig();
const RAW_PORT = Number(arg('port', process.env.PORT || process.env.CLAUDE_REMOTE_PORT || FILE_CFG.port || 8787));
const PORT = (Number.isInteger(RAW_PORT) && RAW_PORT >= 1 && RAW_PORT <= 65535) ? RAW_PORT : 8787;
const HOST_MODE = String(arg('host', process.env.CLAUDE_REMOTE_HOST || FILE_CFG.host || 'auto')).trim() || 'auto';
const ALLOW_LAN = argv.includes('--lan')
  ? true
  : argv.includes('--no-lan')
    ? false
    : (process.env.CLAUDE_REMOTE_LAN != null ? /^(1|true|yes)$/i.test(String(process.env.CLAUDE_REMOTE_LAN)) : Boolean(FILE_CFG.allowLan));
const ALLOWED_ORIGINS = new Set((Array.isArray(FILE_CFG.allowedOrigins) ? FILE_CFG.allowedOrigins : []).map((x) => String(x || '').trim().toLowerCase()).filter(Boolean));
const ALLOWED_HOSTS = new Set((Array.isArray(FILE_CFG.allowedHosts) ? FILE_CFG.allowedHosts : []).map((x) => String(x || '').trim().toLowerCase()).filter(Boolean));
const CWD_ARG = arg('cwd', '');
let CWD = path.resolve(CWD_ARG || FILE_CFG.cwd || process.cwd()); // 新会话默认目录
const TOKEN = String(arg('token', process.env.CLAUDE_REMOTE_TOKEN || process.env.TOKEN || FILE_CFG.token || crypto.randomBytes(24).toString('base64url')));
const TOKEN_HASH = crypto.createHash('sha256').update(TOKEN).digest('hex').slice(0, 16);
const HOOK_SECRET = String(arg('hook-secret', process.env.CLAUDE_REMOTE_HOOK_SECRET || FILE_CFG.hookSecret || '')).trim();
const MODEL = arg('model', '');
const NEW_SESSION_MODEL = MODEL || 'claude-fable-5[1m]'; // 与桌面端新建会话时使用的模型一致
const PERMISSION_MODE = arg('permission-mode', 'default');
const PERMISSION_MODES = ['default', 'auto', 'acceptEdits', 'plan', 'dontAsk', 'bypassPermissions']; // 与桌面端模式列表一致
const SESSION_ARG = arg('session', ''); // 启动后自动附着的会话 ID（可选）
const FOLLOW_DESKTOP = argv.includes('--follow-desktop'); // 随桌面端生命周期：桌面端关闭后自动退出
const SCRIPT_MTIME = (() => { try { return Math.round(fs.statSync(__filename).mtimeMs); } catch { return 0; } })();
const CLAUDE_BIN = resolveClaudeBin(arg('claude', process.env.CLAUDE_BIN || 'claude')); // claude 可执行文件（Linux 上不在 PATH 时用 --claude 指定）

function timingSafeStrEqual(a, b) {
  const ha = crypto.createHash('sha256').update(String(a || '')).digest();
  const hb = crypto.createHash('sha256').update(String(b || '')).digest();
  return crypto.timingSafeEqual(ha, hb);
}
function safeModelArg(model) {
  const s = String(model || '').trim();
  return SAFE_MODEL_RE.test(s) ? s : '';
}

/** 解析 claude 可执行文件：显式给了路径就直接用；否则依次在 PATH 和常见安装位置里找。 */
function resolveClaudeBin(bin) {
  if (path.isAbsolute(bin) || bin.includes('/') || bin.includes('\\')) return bin;
  const dirs = String(process.env.PATH || '').split(path.delimiter).filter(Boolean);
  if (IS_WIN) {
    const exts = /\.(exe|cmd|bat)$/i.test(bin) ? [''] : ['.exe', '.cmd', '.bat'];
    for (const d of dirs) {
      for (const ext of exts) {
        const p = path.join(d, bin + ext);
        try { if (fs.statSync(p).isFile()) return p; } catch {}
      }
    }
    return bin;
  }
  dirs.push(path.join(os.homedir(), '.local', 'bin'), '/usr/local/bin', '/usr/bin', path.join(os.homedir(), '.npm-global', 'bin'));
  for (const d of dirs) {
    const p = path.join(d, bin);
    try { fs.accessSync(p, fs.constants.X_OK); return p; } catch {}
  }
  return bin; // 交给 spawn 去报错
}

/** Windows 下绝不通过 shell:true 启动子进程：若目标为 npm 生成的 .cmd shim，直接解包底层的 .exe 或 .js 入口执行。 */
function resolveClaudeLaunch(bin) {
  const resolved = resolveClaudeBin(bin);
  if (!IS_WIN) return { cmd: resolved, prefix: [] };
  if (/\.exe$/i.test(resolved)) return { cmd: resolved, prefix: [] };
  if (/\.(cmd|bat)$/i.test(resolved)) {
    try {
      const txt = fs.readFileSync(resolved, 'utf8');
      const dir = path.dirname(resolved);
      const exeM = /"%~?dp0%\\([^"\r\n]+\.exe)"/i.exec(txt);
      if (exeM) {
        const target = path.resolve(dir, exeM[1]);
        if (fs.existsSync(target)) return { cmd: target, prefix: [] };
      }
      const jsM = /"%~?dp0%\\([^"\r\n]+\.(?:m?js|cjs))"/i.exec(txt);
      if (jsM) {
        const target = path.resolve(dir, jsM[1]);
        if (fs.existsSync(target)) return { cmd: process.execPath, prefix: [target] };
      }
    } catch {}
  }
  return { cmd: resolved, prefix: [] };
}

// ---------- 子进程环境：以 ~/.claude/settings.json 的 env 块为准（API 环境的关键） ----------
function buildChildEnv() {
  const env = { ...process.env };
  // 本服务常由桌面端插件（SessionStart hook）拉起，继承了桌面 CLI 的进程内变量；子进程带着它们会被当成桌面端自己的会话登记
  // （entrypoint=claude-desktop-3p、共用桌面会话 id），会话列表的归属和镜像判断都会认错。先清掉，再由 settings.json 的 env 块补回合法配置。
  for (const k of Object.keys(env)) {
    if (k === 'CLAUDECODE' || k === 'CLAUDE_PID' || k === 'CLAUDE_EFFORT' || /^CLAUDE_CODE_/.test(k)) delete env[k];
  }
  try {
    const s = JSON.parse(fs.readFileSync(path.join(os.homedir(), '.claude', 'settings.json'), 'utf8'));
    if (s && s.env && typeof s.env === 'object') Object.assign(env, s.env);
  } catch { /* 没有 settings.json 就用当前环境变量 */ }
  // 桌面端 Code 侧栏的 CLI 会话发现（listCliSessions）会过滤掉隐藏入口的转录：sdk-cli（-p 子进程默认）和
  // claude-desktop-3p（从桌面转录 fork 出来会继承的）都不列，手机端发起的会话因此永远不会出现在桌面端。
  // 统一标成 terminal（普通终端 CLI 入口，不在隐藏表里），桌面端才会把这些转录列成 CLI 会话；fork 出的子转录也会带这个标记。
  env.CLAUDE_CODE_ENTRYPOINT = 'terminal';
  return env;
}

// ---------- 全局状态 ----------
const clients = new Set();          // 已认证的 ws 客户端
let transcript = [];                // 发给客户端的精简事件序列（用于回放）
let seq = 0;
let attachMode = 'none';            // 'none' | 'mirror'（只读镜像）| 'live'（真同步：镜像 + 消息管道注入原会话）| 'child'（本服务自己的 CLI 子进程，可写）
let sessionInfo = { session_id: null, cwd: CWD, model: null, name: '', permission_mode: '' };
let busy = false;
let pendingPermissions = new Map(); // request_id -> { tool_name, input, description, suggestions }
let pendingControl = new Map();     // request_id -> { subtype, mode? }
// 手机会话切走后继续在后台跑：sid -> 上下文快照（见 grabCtx / applyCtx / inCtx / parkCurrentChild）
const parkedCtxs = new Map();
let ctxDeadFlag = false;              // 后台上下文处理完后作废（分支没起来就退出 / 进程已退出）
const PARK_IDLE_TTL_MS = 15 * 60 * 1000; // 空闲后台会话进程保留多久（正在生成的一直保留到轮次结束）
let muted = false;                    // 正在处理后台会话的事件：只记进它自己的转录，不推给当前在看的客户端
let bgFg = null;                      // withCtx 处理后台事件期间保存的真实前台上下文（buildSessions 等靠它看前台）
let bgLiveCtx = null;                 // muted 期间切到前台计算时，暂存的当前后台上下文（列表里要显示它仍在运行/忙碌）
const MUTED_STILL_BROADCAST = new Set(['sessions', 'session_completed', 'session_dirs', 'permission_request', 'permission_resolved']);

// 子进程（attachMode === 'child'）
let child = null;
let childRoot = null;               // 子进程运行在哪个根：Windows 本机（winRoot）或某个 WSL 发行版
let childReady = false;
let stdoutBuf = '';
let spawnSeq = 0;                   // 每次启动/杀死子进程递增，用来忽略旧进程的迟到事件
let childContextWindow = null;      // 最近一次 result.modelUsage 给出的上下文窗口大小
let childContextUsed = null;        // 最近一次 result.usage 估算的上下文占用
let lastTurnModel = '';             // 最近一次 assistant 消息里报告的实际模型
let contextCache = { at: 0, data: null }; // get_context_usage 的结果缓存（做完一轮后失效）

// 旁聊常驻子进程（真同步/只读/历史会话用）：--resume 源会话 --fork-session --no-session-persistence，
// 不写入转录、不进会话列表；靠 CLI 的 side_question 控制请求连续问答（客户端把旁聊历史一起带上来）。
let sideChild = null;
let sideChildFresh = false;          // 当前常驻旁聊子进程是否为「新对话」（未 resume 主会话）
let sideSpawnSeq = 0;
let sideBuf = '';
const sidePending = new Map();      // request_id -> { ws, clientReq, question, timer }

// 活动状态（手机/网页底部状态行：正在做什么 + 已用时）
// 对齐桌面端：已用时按「本轮」（用户发出消息起）算，同一轮里换步骤不归零（52s / 57s / 1m46s 是整轮用时）；
// 工具描述转成进行时（"Read rest of …" → "Reading rest of …"），超过 72 字符按桌面端样式截断成 "...".
let activity = null;                // null | { kind: 'thinking'|'text'|'tool', label, since }
let turnAnchor = 0;                 // 本轮起点（用户消息时间）；0 = 当前没有进行中的轮次
let runningTools = new Map();     // toolUseId -> { name, label, since }（正在执行、还没返回结果的工具调用）
let thinkTimer = null;              // 新请求开始后延迟切到 Thinking 的定时器（桌面端等思考真正开始流式输出时才从工具标签切走）
const THINK_SWITCH_MS = 1300;
function turnSince(fallback) { return turnAnchor || fallback || Date.now(); }
function cancelThinkTimer() { if (thinkTimer) { clearTimeout(thinkTimer); thinkTimer = null; } }
function scheduleThinking() {
  cancelThinkTimer();
  thinkTimer = setTimeout(() => {
    thinkTimer = null;
    if (runningTools.size) return;
    emitActivity({ kind: 'thinking', label: 'Thinking', since: turnSince() });
  }, THINK_SWITCH_MS);
  if (thinkTimer.unref) thinkTimer.unref();
}

// ---- 桌面端式工具描述：动词转进行时 ----
const VERB_GERUND = {
  be: 'being', have: 'having', do: 'doing', go: 'going', see: 'seeing', agree: 'agreeing', free: 'freeing', die: 'dying', lie: 'lying', tie: 'tying',
  run: 'running', get: 'getting', set: 'setting', put: 'putting', cut: 'cutting', hit: 'hitting', sit: 'sitting', let: 'letting', begin: 'beginning', forget: 'forgetting',
  stop: 'stopping', drop: 'dropping', crop: 'cropping', tap: 'tapping', map: 'mapping', pop: 'popping', pin: 'pinning', spin: 'spinning', win: 'winning', ban: 'banning',
  plan: 'planning', scan: 'scanning', ship: 'shipping', skip: 'skipping', slip: 'slipping', snap: 'snapping', spot: 'spotting', step: 'stepping', swap: 'swapping', strip: 'stripping',
  trim: 'trimming', grab: 'grabbing', drag: 'dragging', tag: 'tagging', log: 'logging', dig: 'digging', fit: 'fitting', sum: 'summing', zip: 'zipping', chat: 'chatting',
  quit: 'quitting', shop: 'shopping', shut: 'shutting', swim: 'swimming', jog: 'jogging', nod: 'nodding', pat: 'patting', pet: 'petting', plug: 'plugging', prop: 'propping',
  rub: 'rubbing', sip: 'sipping', slam: 'slamming', slim: 'slimming', snip: 'snipping', sob: 'sobbing', stab: 'stabbing', stem: 'stemming', stir: 'stirring',
  strap: 'strapping', stub: 'stubbing', sun: 'sunning', tan: 'tanning', tip: 'tipping', top: 'topping', trap: 'trapping', trek: 'trekking', trip: 'tripping', trot: 'trotting',
  tug: 'tugging', wag: 'wagging', wed: 'wedding', wet: 'wetting', whip: 'whipping', wrap: 'wrapping', zap: 'zapping', commit: 'committing', submit: 'submitting', admit: 'admitting',
  omit: 'omitting', permit: 'permitting', emit: 'emitting', transmit: 'transmitting', format: 'formatting', occur: 'occurring', prefer: 'preferring', refer: 'referring', transfer: 'transferring',
  control: 'controlling', patrol: 'patrolling', compel: 'compelling', excel: 'excelling', expel: 'expelling', propel: 'propelling', rebel: 'rebelling', regret: 'regretting', forbid: 'forbidding',
  equip: 'equipping', label: 'labeling', travel: 'traveling', cancel: 'canceling', model: 'modeling', signal: 'signaling', total: 'totaling', fuel: 'fueling', dial: 'dialing',
  focus: 'focusing', panic: 'panicking', mimic: 'mimicking', picnic: 'picnicking', traffic: 'trafficking', program: 'programming', debug: 'debugging', unplug: 'unplugging', embed: 'embedding',
  redo: 'redoing', undo: 'undoing', outdo: 'outdoing', overrun: 'overrunning', rerun: 'rerunning', outrun: 'outrunning', reset: 'resetting', preset: 'presetting', offset: 'offsetting',
  upset: 'upsetting', input: 'inputting', output: 'outputting', refit: 'refitting', retrofit: 'retrofitting', skim: 'skimming', dim: 'dimming', cram: 'cramming', jam: 'jamming', ram: 'ramming',
  backup: 'backing up', checkout: 'checking out', split: 'splitting', blur: 'blurring', unzip: 'unzipping', unwrap: 'unwrapping', infer: 'inferring', plot: 'plotting',
  screenshot: 'screenshotting', snapshot: 'snapshotting', upsert: 'upserting', scroll: 'scrolling',
};
const VERBS = new Set((
  'check inspect read find measure list locate crop show zoom search verify analyze create look dump wait commit compare build generate rebuild sample review compute ' +
  'separate split scan confirm view test tap dismiss stage copy grep inventory backup sanitize remove trace upload extract upscale print start survey open type restart ' +
  'get install retry make run probe apply expire diff delete push compile load drive kill amend download switch stop update connect see clear fill rotate emulate count capture ' +
  'match query attach back dry-run syntax-check re-analyze re-scan re-verify re-check force-push fast-forward ' +
  'add edit write move rename enable disable configure launch close send sync watch fix refactor debug parse validate ensure assert collect gather report summarize explain ' +
  'describe try use call invoke execute spawn terminate pause resume scroll swipe click press record play save export import convert resize compress blur mask redact clean tidy ' +
  'format lint bundle package deploy publish release tag branch merge rebase stash clone fetch pull checkout reset revert restore archive unarchive pin unpin mute unmute mark ' +
  'highlight select deselect toggle expand collapse hide reveal adjust tune tweak optimize simplify double-check cross-check copy paste cut sort filter append insert replace ' +
  'strip trim pad wrap join encode decode hash encrypt decrypt sign mock stub seed migrate rollback snapshot zip unzip tar dump notify alert prompt ask reply answer post put ' +
  'set place embed mount unmount bind link unlink connect disconnect redirect rewrite reorder reorganize refactor polish simplify harden tighten loosen raise lower increase ' +
  'decrease reduce grow shrink extend shorten widen narrow enlarge expand shrink flush seek forward rewind skip play pause record stop eject loop iterate repeat recurse ' +
  'verify confirm ensure assert test benchmark profile trace sample replay screenshot print log warn throw catch handle retry backoff timeout abort cancel exit quit shutdown ' +
  'init initialize setup bootstrap provision distribute deliver mirror replicate rsync curl ping fetch clone fork merge commit stage push pull tag release publish ' +
  'emit broadcast subscribe listen observe monitor queue enqueue dequeue shift unshift peek poll sleep delay schedule trigger fire exec eval interpret transpile minify beautify ' +
  'prettify typecheck spy bench reinstall uninstall upgrade downgrade patch repair heal troubleshoot diagnose investigate explore examine audit assess evaluate enforce guard ' +
  'protect secure lock unlock restrict allow deny block grant revoke activate deactivate reload refresh synchronize isolate detach dump focus blur submit serialize deserialize ' +
  'transform translate reduce filter group aggregate combine slice splice dedupe deduplicate normalize escape unescape quote unquote unwrap substitute prepend clear empty ' +
  'populate rank score average mean median derive infer estimate approximate round floor clamp limit cap truncate stringify tokenize stem translate compress decompress pack ' +
  'unpack bundle unbundle document annotate comment explain describe outline summarize tabulate enumerate index catalog inventory archive extract unpack overlay underlay ' +
  'animate plot chart visualize draw render paint illustrate sketch draft prototype scaffold template stamp label number page paginate format indent align center justify ' +
  'wrap unwrap split join concat interleave merge diff patch revert undo redo reapply restart retry resume continue proceed advance step walk trace follow track chase'
).split(/\s+/).filter(Boolean));
function matchCase(orig, out) {
  if (orig.length > 1 && orig === orig.toUpperCase()) return out.toUpperCase();
  if (orig[0] === orig[0].toUpperCase()) return out[0].toUpperCase() + out.slice(1);
  return out;
}
function gerundOf(word) {
  const lower = word.toLowerCase();
  if (VERB_GERUND[lower]) return matchCase(word, VERB_GERUND[lower]);
  if (/ie$/.test(lower)) return matchCase(word, lower.slice(0, -2) + 'ying');
  if (/e$/.test(lower) && !/(ee|ye|oe)$/.test(lower)) return matchCase(word, lower.slice(0, -1) + 'ing');
  return matchCase(word, lower + 'ing');
}
/** 桌面端样式："Read rest of buildSessionRow" → "Reading rest of buildSessionRow"；"Connect … and check …" → "Connecting … and checking …"。 */
function gerundizeDescription(desc) {
  const parts = String(desc || '').split(/(\s+)/);
  let wantVerb = true;
  for (let i = 0; i < parts.length; i++) {
    const tok = parts[i];
    if (!tok || /^\s+$/.test(tok)) continue;
    const m = tok.match(/^([^A-Za-z]*)([A-Za-z][A-Za-z'-]*?)([^A-Za-z]*)$/);
    if (!m) { wantVerb = false; continue; }
    const pre = m[1], core = m[2], post = m[3];
    const lower = core.toLowerCase();
    const hy = lower.lastIndexOf('-');
    const tail = hy >= 0 ? lower.slice(hy + 1) : lower;
    if (wantVerb && !/ing$/.test(tail) && (VERBS.has(lower) || VERBS.has(tail))) {
      const coreTail = core.slice(hy >= 0 ? core.lastIndexOf('-') + 1 : 0);
      parts[i] = pre + (hy >= 0 ? core.slice(0, core.lastIndexOf('-') + 1) : '') + gerundOf(coreTail) + post;
    }
    wantVerb = lower === 'and' || lower === 'then' || lower === 'or' || /[,;]$/.test(post);
  }
  return parts.join('');
}
function clipActivityLabel(s) {
  s = String(s || '');
  return s.length > 72 ? s.slice(0, 69).trimEnd() + '...' : s;
}
function prettyToolName(name) { const n = String(name || ''); return n.startsWith('mcp__') ? n.slice(5).replace(/__/g, '/') : n; }
function toolActivityLabel(name, input, desc) {
  const d = String(desc || (input && typeof input === 'object' && typeof input.description === 'string' ? input.description : '') || '').replace(/\s+/g, ' ').trim();
  if (d) return clipActivityLabel(gerundizeDescription(d.slice(0, 160)));
  const n = prettyToolName(name);
  const s = summarizeInput(name || '', input || {}).replace(/\s+/g, ' ').trim();
  // 空输入（Read 等不带 description 的工具在 call-started 里可能只有 {}）时只显示工具名，别显示 "Read · {}"
  return clipActivityLabel(s && s !== n && s !== '{}' && s !== '[]' ? n + ' · ' + s : n);
}
function emitActivity(next, quiet = false) {
  if (!next) { turnAnchor = 0; cancelThinkTimer(); }
  const same = (!next && !activity) || (next && activity && next.kind === activity.kind && next.label === activity.label && next.since === activity.since);
  if (same) return;
  activity = next;
  if (quiet) return;
  if (next) broadcast({ type: 'activity', active: true, kind: next.kind, label: next.label, since: next.since, elapsed_ms: Math.max(0, Date.now() - next.since) }, { store: false });
  else broadcast({ type: 'activity', active: false }, { store: false });
}
let callStarted = new Map(); // toolUseId -> { label, since }（转录里 call-started 行的真实开始时间与描述）
function activityToolStart(id, name, input, desc, since, quiet = false) {
  if (!id) return;
  cancelThinkTimer();
  const cs = callStarted.get(id); if (cs) callStarted.delete(id);
  const label = cs ? cs.label : toolActivityLabel(name, input, desc);
  const start = turnSince(cs ? cs.since : since);
  runningTools.set(id, { name: name || '', label, since: start });
  emitActivity({ kind: 'tool', label, since: start }, quiet);
}
function activityToolEnd(id, since, quiet = false) {
  if (id) runningTools.delete(id);
  if (runningTools.size) { const last = [...runningTools.values()].pop(); emitActivity({ kind: 'tool', label: last.label, since: turnSince() }, quiet); return; }
  // 工具跑完后桌面端仍显示这个工具的进行时描述，直到下一步思考真正开始流式输出才切到 Thinking（见 scheduleThinking / 子进程的 thinking_delta）
}
function activityClear(quiet = false) { runningTools.clear(); callStarted.clear(); cancelThinkTimer(); emitActivity(null, quiet); }
function tsOfLine(j) { const t = j && Date.parse(j.timestamp); return Number.isFinite(t) ? t : Date.now(); }
/** call-started 行的 input 一般是对象；个别版本/宿主里是 python-dict 风格的字符串，从里面抠出 description。 */
function descFromInput(input) {
  if (input && typeof input === 'object') return typeof input.description === 'string' ? input.description : '';
  if (typeof input === 'string') {
    const m = input.match(/['"]description['"]\s*:\s*(['"])((?:\\.|(?!\1).)*)\1/);
    return m ? m[2].replace(/\\(['"\\])/g, '$1') : '';
  }
  return '';
}
function onCallStarted(j, quiet = false) {
  const id = j.toolUseId; if (!id) return;
  const label = toolActivityLabel(j.name, j.input, descFromInput(j.input));
  const since = turnSince(tsOfLine(j));
  const r = runningTools.get(id);
  if (r) { r.label = label; r.since = since; emitActivity({ kind: 'tool', label, since }, quiet); }
  else callStarted.set(id, { label, since });
}
/** 会话事件 → 活动状态（已用时按本轮起点算；quiet 用于历史静默回放，只记录不广播）。 */
function trackLiveEvent(ev, since, quiet = false) {
  const t = since || Date.now();
  if (ev.type === 'user') { turnAnchor = t; if (!runningTools.size) emitActivity({ kind: 'thinking', label: 'Thinking', since: turnAnchor }, quiet); }
  else if (ev.type === 'tool_use') activityToolStart(ev.id, ev.name, null, ev.desc, t, quiet);
  else if (ev.type === 'tool_result') { if (runningTools.has(ev.tool_use_id)) activityToolEnd(ev.tool_use_id, t, quiet); }
  else if (ev.type === 'delta') {
    if (ev.kind === 'thinking') { if (!runningTools.size && (!activity || activity.kind !== 'thinking')) { cancelThinkTimer(); emitActivity({ kind: 'thinking', label: 'Thinking', since: turnSince(t) }, quiet); } }
    else if (!runningTools.size && (!activity || activity.kind !== 'text')) { cancelThinkTimer(); emitActivity({ kind: 'text', label: 'Responding', since: turnSince(t) }, quiet); }
  } else if (ev.type === 'turn_end') { runningTools.clear(); callStarted.clear(); cancelThinkTimer(); emitActivity(null, quiet); }
}

// 镜像（attachMode === 'mirror'）
let mirror = null;                  // { sessionId, pid, file, offset, pending, lastStatus, timer, regTimer, hostId, ... }
// 桌面端刚 Rewind、还没发下一条消息时的等待态（attachMode === 'waiting'）：等新 CLI 起来后自动切到镜像/真同步
let wait = null;                    // { hostId, leaf, parent, cut, file, root, since, timer }
// 桌面端会话回退/重启后等待新 CLI 出现的宽限期与截止时间
const REWIND_WAIT_MS = 2000;
const REWIND_FOLLOW_MS = 15 * 60 * 1000;

// 用户消息身份：msg_id（转录行 uuid）→ { parent, text, att }，供长按菜单的 Fork / Rewind / Edit 定位切点
let userMarks = new Map();
function rememberMark(msgId, parent, text, att) {
  if (!msgId) return;
  userMarks.set(msgId, { parent: parent || '', text: text || '', att: !!att });
  if (userMarks.size > 4000) { let n = 0; for (const k of userMarks.keys()) { userMarks.delete(k); if (++n > 1000) break; } }
}

// 子进程模式：从某条消息分出分支（Fork / Rewind / Edit）时的待办状态
let pendingAttach = null;           // { op, prevSid, prevMode, sendText, sendUuid, cutFile, anchor }：分支子进程发出 system/init 前有效
let lastChildOpts = null;           // 最近一次 spawnChild 的参数（Fork / Rewind 时沿用 model / effort / permissionMode）
let lastChildStderr = '';
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function log(...a) { console.log(new Date().toLocaleTimeString(), ...a); }

// ---------- 广播 ----------
// 历史回放事件上限：原先只有 500 条，长会话回放后只剩最后一轮；现在按条数与字节双上限（够装下完整祖先链），
// 真正超长的会话也只会丢掉最早的片段而不是整轮。
const MAX_TRANSCRIPT_EVENTS = 8000;
const MAX_TRANSCRIPT_BYTES = 32 * 1024 * 1024;
const INITIAL_HISTORY_EVENTS = 220;
const INITIAL_HISTORY_BYTES = 1024 * 1024;
let transcriptBytes = 0;
const SERVER_BOOT_ID = Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 6);
let transcriptGen = 0;
function transcriptEpoch() { return SERVER_BOOT_ID + ':' + transcriptGen; }
/**
 * 历史内容指纹链：只对「历史回放也会重现」的语义事件（用户消息 / 正文与思考 / 工具调用 / 工具结果 / 回合结束）
 * 算链式指纹（每条事件 _f = sha1(上一条._f + 归一化签名)），seq / 瞬时通知 / 说明文字等易变字段不进指纹。
 * 电话端把上次同步到的指纹存本地，再次打开会话时带 resume_fp 回来：
 *  - 与当前尾部指纹相同 → 内容没变，服务端只回 attached，不下发任何历史；
 *  - 在历史链里能定位到某个中间位置 → 只补发那之后新增的事件（history_delta）；
 *  - 定位不到（会话被回退/重写/截断）→ 退回整页 history。
 * 指纹在 record() 里增量维护（只有尾部 delta 会因追加文本而重算最后一条的 _f，O(1)）。
 */
const CHAIN_EMPTY = crypto.createHash('sha1').update('').digest('hex');
function chainStep(prev, sig) {
  if (!sig) return prev || CHAIN_EMPTY;
  return crypto.createHash('sha1').update(prev || '').update(sig).digest('hex');
}
function evFingerprintSig(ev) {
  if (!ev || typeof ev !== 'object') return '';
  switch (ev.type) {
    case 'user': {
      const id = ev.msg_id ? 'm:' + ev.msg_id : 't:' + String(ev.text || '');
      const att = Array.isArray(ev.attachments) && ev.attachments.length ? '|' + ev.attachments.map((a) => (a && a.id) || '').join(',') : '';
      return 'u|' + id + att;
    }
    case 'delta': return 'd|' + (ev.kind || '') + '|' + crypto.createHash('sha1').update(String(ev.text || '')).digest('hex');
    case 'tool_use': return 'tu|' + String(ev.id || '');
    case 'tool_result': return 'tr|' + String(ev.tool_use_id || '') + '|' + (ev.is_error ? '1' : '0');
    case 'turn_end': return 'te';
    default: return '';
  }
}
function defineHidden(obj, key, val) {
  Object.defineProperty(obj, key, { value: val, writable: true, enumerable: false });
}
/** 当前 transcript 尾部的历史内容指纹。 */
function transcriptFpCurrent() {
  if (!transcript.length) return CHAIN_EMPTY;
  return transcript[transcript.length - 1]._f || CHAIN_EMPTY;
}
/** 在 transcript 里定位某指纹对应的最后一条事件下标；没有返回 -1。 */
function transcriptFpIndex(fp) {
  for (let i = transcript.length - 1; i >= 0; i--) {
    const e = transcript[i];
    if (e && e._f === fp) return i;
  }
  return -1;
}
function clearTranscript() { transcript = []; seq = 0; transcriptBytes = 0; transcriptGen++; resetTurnPlan(); bgReset(); }
function evSize(ev, n) { if (Object.prototype.hasOwnProperty.call(ev, '_sz')) ev._sz = n; else Object.defineProperty(ev, '_sz', { value: n, writable: true, enumerable: false }); }
function evStartSeq(ev, n) { if (Object.prototype.hasOwnProperty.call(ev, '_startSeq')) ev._startSeq = n; else Object.defineProperty(ev, '_startSeq', { value: n, writable: true, enumerable: false }); }
function trimTranscript() {
  while (transcript.length > MAX_TRANSCRIPT_EVENTS || (transcriptBytes > MAX_TRANSCRIPT_BYTES && transcript.length > 1)) {
    const old = transcript.shift();
    transcriptBytes -= old._sz || 0;
  }
}
function record(ev) {
  ev.seq = ++seq;
  if (ev.type === 'delta' && transcript.length) {
    const last = transcript[transcript.length - 1];
    if (last.type === 'delta' && last.kind === ev.kind) {
      if (!last._startSeq) evStartSeq(last, last.seq);
      const add = (ev.text || '').length;
      last.text += ev.text; last.seq = ev.seq;
      evSize(last, (last._sz || 0) + add);
      // 合并后的正文变了：用上一条的 _f + 新的正文签名重算本条指纹
      const prevF = transcript.length > 1 ? (transcript[transcript.length - 2]._f || CHAIN_EMPTY) : CHAIN_EMPTY;
      defineHidden(last, '_f', chainStep(prevF, evFingerprintSig(last)));
      last.fp = last._f; // 对外可见的指纹（手机端缓存靠它续传）
      last.start_seq = last._startSeq; // 同一段正文的起始 seq：客户端据此把流式分片合并成回放格式的累积全文
      ev.fp = last._f;   // 本次下发的分片也带上合并后的尾部指纹
      ev.start_seq = last._startSeq;
      ev.chunk = true;   // 实时流式分片（text 只是增量）；转录里的合并事件不带此标记，text 是累积全文
      transcriptBytes += add;
      trimTranscript();
      return ev;
    }
  }
  let sz; try { sz = JSON.stringify(ev).length; } catch { sz = 200; }
  evSize(ev, sz);
  const prevF = transcript.length ? (transcript[transcript.length - 1]._f || CHAIN_EMPTY) : CHAIN_EMPTY;
  defineHidden(ev, '_f', chainStep(prevF, evFingerprintSig(ev)));
  ev.fp = ev._f;
  if (ev.type === 'delta' && !ev.start_seq) ev.start_seq = ev.seq;
  transcript.push(ev);
  transcriptBytes += sz;
  trimTranscript();
  return ev;
}
/** 按事件条数 + 字节双上限切出历史窗口，避免超长会话单帧推几十 MB 把手机端压爆。 */
function historyPage({ beforeSeq = 0, limit = INITIAL_HISTORY_EVENTS, maxBytes = INITIAL_HISTORY_BYTES } = {}) {
  let end = transcript.length;
  if (beforeSeq > 0) {
    let idx = transcript.findIndex((e) => (e && e.seq || 0) >= beforeSeq);
    end = idx >= 0 ? idx : 0;
  }
  let start = end;
  let bytes = 0;
  while (start > 0 && (end - start) < limit) {
    const sz = (transcript[start - 1] && transcript[start - 1]._sz) || 256;
    if (start < end && bytes + sz > maxBytes) break;
    start--;
    bytes += sz;
  }
  // 尽量不要把 tool_result 切在页首而把对应的 tool_use 留在上一页
  let back = 0;
  while (start > 0 && back < 30 && transcript[start] && transcript[start].type === 'tool_result') {
    const sz = (transcript[start - 1] && transcript[start - 1]._sz) || 256;
    if (bytes + sz > maxBytes * 1.5) break;
    start--;
    bytes += sz;
    back++;
  }
  const items = transcript.slice(start, end);
  return {
    items,
    total: transcript.length,
    remaining: start,
    has_more: start > 0,
    before_seq: items.length ? (items[0].seq || 0) : 0,
  };
}
const MAX_WS_BUFFERED = 8 * 1024 * 1024;
function safeWsSend(ws, payload) {
  if (!ws || ws.readyState !== 1) return false;
  if ((ws.bufferedAmount || 0) > MAX_WS_BUFFERED) {
    try { ws.terminate(); } catch {}
    return false;
  }
  try { ws.send(payload); return true; } catch { return false; }
}
function broadcast(ev, { store = true } = {}) {
  if (store) record(ev);
  if (muted && !MUTED_STILL_BROADCAST.has(ev.type)) return;
  const s = JSON.stringify(ev);
  for (const c of [...clients]) safeWsSend(c, s);
}
function sendTo(ws, ev) { safeWsSend(ws, JSON.stringify(ev)); }

// =====================================================================
// 会话发现：桌面端实时注册表 + 历史转录文件
// =====================================================================
function sanitizeProjectDir(cwd) { return String(cwd).replace(/[^A-Za-z0-9]/g, '-'); }
function isAlive(pid) {
  try { process.kill(pid, 0); return true; } catch (e) { return !!(e && e.code === 'EPERM'); }
}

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

// =====================================================================
// 桌面端会话存储 / 侧栏分组 / 用量账本（只读）
// 桌面端把每个会话登记在 %LOCALAPPDATA%/Claude-3p/claude-code-sessions/<账号>/<工作区>/local_<uuid>.json，
// 侧栏分组在 claude_desktop_config.json 的 preferences.epitaxyPrefs，用量账本在 local-agent-mode-sessions/…/usage-ledger/*.ndjson。
// 手机端的改名 / 置顶 / 归档 / 删除 / 移动分组不直接改桌面端文件（桌面端内存里有一份状态，会被覆盖），
// 而是记在本服务自己的 ~/.claude-remote/overrides.json（按会话 ID），展示时覆盖在桌面端记录之上。
// =====================================================================
const CLAUDE_REMOTE_DIR = path.join(os.homedir(), '.claude-remote');
const OVERRIDES_FILE = path.join(CLAUDE_REMOTE_DIR, 'overrides.json');
const DESKTOP_CONFIG_FILE = IS_WIN ? path.join(process.env.LOCALAPPDATA || path.join(os.homedir(), 'AppData', 'Local'), 'Claude-3p', 'claude_desktop_config.json') : '';

function desktopBaseDir() {
  if (!IS_WIN) return '';
  return path.join(process.env.LOCALAPPDATA || path.join(os.homedir(), 'AppData', 'Local'), 'Claude-3p');
}

function findDesktopStoreDirs() {
  const base = path.join(desktopBaseDir(), 'claude-code-sessions');
  if (!IS_WIN) return [];
  const out = [];
  try {
    for (const acct of fs.readdirSync(base)) {
      const a = path.join(base, acct);
      try { if (!fs.statSync(a).isDirectory()) continue; } catch { continue; }
      for (const ws of fs.readdirSync(a)) {
        const w = path.join(a, ws);
        try { if (fs.statSync(w).isDirectory() && fs.readdirSync(w).some((f) => /^local_.*\.json$/.test(f))) out.push(w); } catch {}
      }
    }
  } catch {}
  return out;
}

let desktopCache = { at: 0, records: [], byCli: new Map(), byId: new Map(), byPrior: new Map(), byEdgeChild: new Map() };
function desktopStore() {
  if (Date.now() - desktopCache.at < 3000) return desktopCache;
  const records = []; const byCli = new Map(); const byId = new Map();
  for (const dir of findDesktopStoreDirs()) {
    let names = [];
    try { names = fs.readdirSync(dir).filter((f) => /^local_.*\.json$/.test(f)); } catch { continue; }
    for (const f of names) {
      let j; try { j = JSON.parse(fs.readFileSync(dir + '/' + f, 'utf8')); } catch { continue; }
      if (!j || typeof j.sessionId !== 'string') continue;
      const rec = {
        file: dir + '/' + f,
        id: j.sessionId, cli: typeof j.cliSessionId === 'string' ? j.cliSessionId : '',
        title: typeof j.title === 'string' ? j.title : '', titleSource: j.titleSource || '',
        cwd: j.cwd || '', originCwd: j.originCwd || '', isStarred: !!j.isStarred, isArchived: !!j.isArchived,
        model: j.model || '', effort: j.effort || '', ultracode: !!(j.sessionSettings && j.sessionSettings.ultracode),
        permissionMode: j.permissionMode || '', completedTurns: j.completedTurns || 0,
        lastActivityAt: j.lastActivityAt || j.lastFocusedAt || 0, createdAt: j.createdAt || 0,
        sourceRepo: j.sourceRepo || '', distro: (j.wslConfig && j.wslConfig.distro) || '',
        // 回退链：桌面端 Rewind / Fork 后 cliSessionId 会换成新值，旧值记在下面这些字段里
        priorCli: Array.isArray(j.priorCliSessionIds) ? j.priorCliSessionIds.filter((x) => typeof x === 'string') : [],
        givenUp: Array.isArray(j.givenUpCliSessionIds) ? j.givenUpCliSessionIds.filter((x) => typeof x === 'string') : [],
        rewindEdges: Array.isArray(j.rewindEdges) ? j.rewindEdges.filter((e) => e && typeof e === 'object') : [],
        forkedFrom: typeof j.forkedFromSessionId === 'string' ? j.forkedFromSessionId : '',
        // 桌面端启动会话时选的「已保存环境」（侧栏按 savedEnvironment 分组时的归属）
        startedEnv: typeof j.startedFromEnvironmentId === 'string' ? j.startedFromEnvironmentId : '',
        envScope: typeof j.envScopeId === 'string' ? j.envScopeId : '',
        // 桌面端原生用户 Fork（claude-fork）派生的子会话
        spawnedUserFork: !!(j.spawnedFrom && j.spawnedFrom.userFork === true),
        spawnedFromSid: j.spawnedFrom && typeof j.spawnedFrom.sessionId === 'string' ? j.spawnedFrom.sessionId : '',
        isFork: !!(j.forkedFromSessionId || (j.spawnedFrom && (j.spawnedFrom.userFork || j.spawnedFrom.sideSession))),
        // 桌面端点了「Rewind to here」但还没发下一条消息时，回退目标（forkPoint 的 uuid）记在这里
        pendingRewindTo: typeof j.pendingRewindTo === 'string' ? j.pendingRewindTo : '',
      };
      records.push(rec); byId.set(rec.id, rec); if (rec.cli) byCli.set(rec.cli, rec);
    }
  }
  records.sort((a, b) => (b.lastActivityAt || 0) - (a.lastActivityAt || 0));
  // 旧 cliSessionId → 现在接管它的记录（回退/派生后桌面端仍在用的那个会话）
  const byPrior = new Map();
  for (const r of records) for (const old of r.priorCli) if (!byPrior.has(old)) byPrior.set(old, r);
  // 回退链上的节点都归这条记录：Rewind 写进 rewindEdges 的新 cli id（child）在桌面端发出下一条消息前还不是 cliSessionId
  const byEdgeChild = new Map();
  for (const r of records) for (const e of r.rewindEdges) {
    for (const k of ['parent', 'child']) {
      const x = e && typeof e[k] === 'string' ? e[k] : '';
      if (!x || x === r.cli) continue;
      if (k === 'child') { if (!byEdgeChild.has(x)) byEdgeChild.set(x, r); }
      if (!byPrior.has(x)) byPrior.set(x, r);
    }
  }
  for (const r of records) for (const old of r.givenUp) if (old !== r.cli && !byPrior.has(old)) byPrior.set(old, r);
  desktopCache = { at: Date.now(), records, byCli, byId, byPrior, byEdgeChild };
  return desktopCache;
}

/** 回退链末端：沿 rewindEdges（parent→child）从当前 cliSessionId 走到底。桌面端点了 Rewind 但还没发下一条消息时，
 *  记录里的 cliSessionId 仍停在旧值，最新 cli id 只出现在 rewindEdges 的 child 上。 */
function rewindLeafOf(rec) {
  if (!rec) return '';
  const nextOf = new Map();
  let lastChild = '';
  for (const e of rec.rewindEdges || []) {
    if (!e || typeof e.parent !== 'string' || typeof e.child !== 'string' || !e.parent || !e.child || e.parent === e.child) continue;
    if (!nextOf.has(e.parent)) nextOf.set(e.parent, e.child);
    lastChild = e.child;
  }
  const walk = (start) => { let cur = start; const seen = new Set(); while (cur && nextOf.has(cur) && !seen.has(cur)) { seen.add(cur); cur = nextOf.get(cur); } return cur; };
  let leaf = rec.cli ? walk(rec.cli) : '';
  if (!leaf && lastChild) leaf = walk(lastChild);
  return leaf || rec.cli || '';
}

/** 某个 cli 会话 id 现在归哪个桌面端记录所有（包括被 Rewind 换下来的旧 id 和回退链上的新 id）。 */
function desktopRecordForCli(sid) {
  if (!sid) return null;
  const ds = desktopStore();
  return ds.byCli.get(sid) || ds.byPrior.get(sid) || ds.byEdgeChild.get(sid) || null;
}
/** 旧 cli 会话 id → 桌面端这条会话回退链末端的 cli id（没有归属就原样返回）。 */
function currentCliOf(sid) {
  if (!sid) return sid;
  const ds = desktopStore();
  const rec = ds.byCli.get(sid) || ds.byPrior.get(sid) || ds.byEdgeChild.get(sid) || null;
  if (!rec) return sid;
  const leaf = rewindLeafOf(rec);
  return leaf || sid;
}
/** 回退链已被换下来的旧 cli 会话 id：列表里不再单列（它们属于同一个会话）。 */
function supersededCliSet() {
  const out = new Set();
  for (const r of desktopStore().records) {
    const leaf = rewindLeafOf(r) || r.cli;
    for (const x of r.priorCli) if (x !== leaf) out.add(x);
    for (const x of r.givenUp) if (x !== leaf) out.add(x);
    for (const e of r.rewindEdges || []) {
      if (e && typeof e.parent === 'string' && e.parent && e.parent !== leaf) out.add(e.parent);
      if (e && typeof e.child === 'string' && e.child && e.child !== leaf) out.add(e.child);
    }
    if (r.cli && r.cli !== leaf) out.add(r.cli); // 桌面端已 Rewind、还没发下一条消息：记录里的旧 cli id 也归到回退末端名下
  }
  for (const r of desktopStore().records) { const lf = rewindLeafOf(r) || r.cli; if (lf) out.delete(lf); }
  return out;
}

/** 桌面端是否停在「已点 Rewind / 刚回退，但还没发下一条消息」：回退链末端的新 CLI 没起来，记录也还没推进到它。
 *  返回 { leaf, cut, file, parent }；会话在运行、或只是普通已关闭的会话时返回 null。 */
function pendingRewindOf(rec, lives) {
  if (!rec) return null;
  const leaf = rewindLeafOf(rec);
  if (!leaf) return null;
  if (rec.givenUp.includes(leaf)) return null; // 回退出来的新 id 已被桌面端放弃
  const list = lives || listLiveSessions();
  if (list.some((x) => x.sessionId === leaf)) return null; // 新 CLI 已经起来了
  const edges = (rec.rewindEdges || []).filter((e) => e && e.child === leaf);
  const edge = edges.length ? edges[edges.length - 1] : null;
  const pending = !!rec.pendingRewindTo || (!!edge && rec.cli !== leaf);
  if (!pending) return null;
  const cut = edge && typeof edge.forkPoint === 'string' && edge.forkPoint ? edge.forkPoint : (rec.pendingRewindTo || '');
  const parent = (edge && typeof edge.parent === 'string' && edge.parent) || rec.cli || '';
  const cwd = rec.cwd || rec.originCwd || '';
  const cands = [parent, rec.cli, ...rec.priorCli.slice().reverse()].filter((x, i, a) => x && a.indexOf(x) === i);
  let file = '';
  for (const id of cands) { file = findTranscript(id, cwd) || ''; if (file) break; }
  return { leaf, cut, file, parent };
}

let desktopPrefsCache = { at: 0, sections: [], groups: [], assignments: {}, pinnedOrder: [], sessionsGroupBy: 'savedEnvironment' };
function desktopPrefs() {
  if (Date.now() - desktopPrefsCache.at < 3000) return desktopPrefsCache;
  let sections = [], groups = [], assignments = {}, pinnedOrder = [];
  try {
    const j = JSON.parse(fs.readFileSync(DESKTOP_CONFIG_FILE, 'utf8'));
    const prefs = (j && j.preferences && j.preferences.epitaxyPrefs) || {};
    for (const [k, v] of Object.entries(prefs)) {
      if (!v || typeof v !== 'object') continue;
      if (/dframe-code-sections$/.test(k)) {
        for (const scope of Object.values(v)) {
          if (scope && Array.isArray(scope.sections) && !sections.length) {
            // groupBy 是桌面端侧栏该分组内的细分方式：sessions 区默认 savedEnvironment（按已保存环境 / 文件夹分桶）
            sections = scope.sections.map((s) => ({ id: String(s.id || ''), kind: String(s.kind || ''), name: String(s.name || ''), order: Number(s.order) || 0, collapsed: !!s.collapsed, shown: s.shown !== false, groupBy: String(s.groupBy || '') })).sort((a, b) => a.order - b.order);
          }
        }
      } else if (/dframe-group-scopes$/.test(k)) {
        for (const scope of Object.values(v)) {
          if (scope && Array.isArray(scope.groups) && !groups.length) {
            groups = scope.groups.map((g) => ({ id: String((g && g.id) || ''), name: String((g && g.name) || '') }));
            if (scope.assignments && typeof scope.assignments === 'object') assignments = scope.assignments;
          }
        }
      } else if (/dframe-local-slice$/.test(k)) {
        if (Array.isArray(v.pinnedOrder) && !pinnedOrder.length) pinnedOrder = v.pinnedOrder.slice();
        else for (const scope of Object.values(v)) {
          if (scope && Array.isArray(scope.pinnedOrder) && !pinnedOrder.length) pinnedOrder = scope.pinnedOrder.slice();
        }
      }
    }
  } catch { /* 没有桌面端配置就按空分组处理 */ }
  const sessionsSec = sections.find((s) => s.kind === 'sessions');
  const sessionsGroupBy = sessionsSec && sessionsSec.groupBy ? sessionsSec.groupBy : 'savedEnvironment';
  desktopPrefsCache = { at: Date.now(), sections, groups, assignments, pinnedOrder, sessionsGroupBy };
  return desktopPrefsCache;
}

/** 桌面端的「已保存环境」目录（ccd-session-presets.json）：侧栏按 savedEnvironment 分组时，每个预设目录就是一个分组。 */
let desktopPresetsCache = { at: 0, presets: [] };
function desktopPresets() {
  if (Date.now() - desktopPresetsCache.at < 5000) return desktopPresetsCache.presets;
  const presets = [];
  try {
    const j = JSON.parse(fs.readFileSync(path.join(desktopBaseDir(), 'ccd-session-presets.json'), 'utf8'));
    const accts = (j && j.byAccount) || {};
    for (const acct of Object.keys(accts)) {
      const list = accts[acct] && Array.isArray(accts[acct].presets) ? accts[acct].presets : [];
      for (const p of list) {
        if (!p || typeof p.id !== 'string' || !p.target || typeof p.target !== 'object') continue;
        if (presets.some((x) => x.id === p.id)) continue;
        presets.push({ id: p.id, name: String(p.name || ''), kind: String(p.target.kind || 'local'), cwd: String(p.target.cwd || ''), wslDistro: String(p.target.wslDistro || '') });
      }
    }
  } catch { /* 没有预设目录就不做环境分组 */ }
  desktopPresetsCache = { at: Date.now(), presets };
  return presets;
}
function normCwd(p) { return String(p || '').replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase(); }
/** 会话的 cwd 属于哪个 git 仓库根（找不到 .git 就按 cwd 本身；WSL 的 Linux 路径在 Windows 上无法探测，直接用 cwd）。 */
function gitRootOf(cwd) {
  if (!cwd || cwd.startsWith('/')) return cwd;
  try {
    let g = path.resolve(cwd);
    for (let i = 0; i < 6; i++) {
      if (fs.existsSync(path.join(g, '.git'))) return g;
      const par = path.dirname(g);
      if (par === g) break;
      g = par;
    }
  } catch {}
  return cwd;
}
/** 桌面端侧栏 savedEnvironment 分桶规则（对应桌面端 gCn / iz / t5）：
 *  已保存环境（记录里的 startedFromEnvironmentId / 预设目录的 cwd 命中）→ 环境桶，标签=预设名；
 *  没有文件夹（无 cwd 或 scratch 工作区）→ 「此电脑」桶；
 *  其余 → 按 git 仓库根 / 目录归档，标签=目录名（主目录显示 ~）。 */
function folderGroupInfo(rec, cwd, envLabel) {
  const presets = desktopPresets();
  const target = cwd || (rec && (rec.cwd || rec.originCwd)) || '';
  const isWsl = /^WSL\b/.test(String(envLabel || '')) || target.startsWith('/');
  const wslDistro = (rec && rec.distro) || ((/^WSL\s*·\s*(.+)$/.exec(String(envLabel || '')) || [])[1] || '');
  let env = null;
  if (rec && rec.startedEnv) env = presets.find((p) => p.id === rec.startedEnv) || null;
  if (!env && rec && rec.envScope) env = presets.find((p) => p.id === rec.envScope) || null;
  // 预设目录命中 cwd 或其 git 根即归入对应的「已保存环境」（含 WSL 预设与手机分支，避免同一目录被拆成环境桶+文件夹桶两个）
  if (!env && target) {
    const root = gitRootOf(target);
    const nt = normCwd(target), nr = normCwd(root);
    env = presets.find((p) => {
      if (!p.cwd) return false;
      const pWsl = !!p.wslDistro || p.kind === 'wsl' || p.cwd.startsWith('/');
      if (pWsl !== isWsl) return false;
      if (isWsl && p.wslDistro && wslDistro && p.wslDistro.toLowerCase() !== wslDistro.toLowerCase()) return false;
      const pc = normCwd(p.cwd);
      return pc === nt || pc === nr;
    }) || null;
  }
  if (env) return { kind: 'env', id: env.id, name: env.name || baseNameOf(env.cwd) || env.id.slice(0, 8), wsl: !!env.wslDistro || isWsl };
  if (!target || /scratch-workspaces/i.test(target)) return { kind: 'none', id: 'default', name: 'This computer', wsl: false };
  const root = gitRootOf(target);
  let label = baseNameOf(root);
  try { if (!isWsl && normCwd(root) === normCwd(os.homedir())) label = '~'; } catch {}
  return { kind: 'folder', id: normCwd(root), name: label || '~', wsl: isWsl };
}
/** 桌面端 fork 的命名规则 NN(e)：无后缀 → 「X (fork)」，已有 (fork) / (fork N) → 依次递增「X (fork 2)」「X (fork 3)」。 */
function forkTitleFor(title) {
  const base = String(title || '');
  const m = base.match(/^(.*) \(fork(?: (\d+))?\)$/);
  if (!m) return base + ' (fork)';
  const n = m[2] ? Number(m[2]) + 1 : 2;
  return m[1] + ' (fork ' + n + ')';
}
/** 列表里 fork 分支的显示名：旧记录没带后缀的按 NN 规则补上「 (fork)」，已带后缀的原样。 */
function displayedForkName(bi, fallback) {
  const raw = String((bi && bi.name) || fallback || '');
  if (bi && bi.kind === 'fork' && raw && !/ \(fork(?: \d+)?\)$/.test(raw)) return forkTitleFor(raw);
  return raw;
}
/** 派生新 fork 时的显示名：对「父会话在列表里的显示名」套桌面端 NN(e) 规则（父是 (fork) → 新子行 (fork 2)，父是 (fork 2) → (fork 3)）；
 *  同名已被同一父会话下已有的 fork 占用时继续按 NN 递增，避免两条子行同名。
 *  parentOf(sid) 返回该会话在列表里代表的 id（桌面端回退链取当前 cli id）。 */
function forkNameFor(parentSid, parentDisplayedTitle, parentOf) {
  let name = forkTitleFor(parentDisplayedTitle || '');
  const used = new Set();
  try {
    const b = loadBranches();
    for (const [sid, bi] of Object.entries(b)) {
      if (!bi || bi.kind !== 'fork') continue;
      if (parentOf(bi.from || bi.resumeSid || '') !== parentSid) continue;
      used.add(displayedForkName(bi, ''));
    }
  } catch {}
  for (let i = 0; i < 50 && used.has(name); i++) name = forkTitleFor(name);
  return name;
}

/** 桌面端用量账本（逐轮汇总到会话）：为只读/真同步会话提供花费、轮数、工具次数等桌面端看不到的统计。 */
let ledgerCache = { at: 0, bySession: new Map() };
function usageLedger() {
  if (Date.now() - ledgerCache.at < 10000) return ledgerCache;
  const bySession = new Map();
  if (IS_WIN) {
    const base = path.join(desktopBaseDir(), 'local-agent-mode-sessions');
    const dayFiles = [];
    try {
      for (const acct of fs.readdirSync(base)) {
        const a = path.join(base, acct);
        let ws = []; try { ws = fs.readdirSync(a); } catch { continue; }
        for (const w of ws) {
          const led = path.join(a, w, 'usage-ledger');
          try { for (const f of fs.readdirSync(led)) if (/^\d{4}-\d{2}-\d{2}\.ndjson$/.test(f)) dayFiles.push(path.join(led, f)); } catch {}
        }
      }
    } catch {}
    dayFiles.sort();
    for (const p of dayFiles.slice(-14)) {
      let txt; try { txt = fs.readFileSync(p, 'utf8'); } catch { continue; }
      for (const line of txt.split('\n')) {
        if (!line.trim()) continue;
        let j; try { j = JSON.parse(line); } catch { continue; }
        const sid = j && j.sessionId;
        if (typeof sid !== 'string' || !sid.startsWith('local_')) continue;
        const e = bySession.get(sid) || { input: 0, output: 0, cache_read: 0, cache_write: 0, cost: 0, turns: 0, tools: {}, last: 0 };
        for (const m of Object.values(j.models || {})) {
          e.input += m.inputTokens || 0; e.output += m.outputTokens || 0;
          e.cache_read += m.cacheReadTokens || 0; e.cache_write += m.cacheWriteTokens || 0;
          if (m.cost && typeof m.cost.usd === 'number') e.cost += m.cost.usd;
        }
        for (const [t, n] of Object.entries(j.tools || {})) e.tools[t] = (e.tools[t] || 0) + (n || 0);
        if (j.origin === 'turn') e.turns++;
        if (j.ts > e.last) e.last = j.ts;
        bySession.set(sid, e);
      }
    }
  }
  ledgerCache = { at: Date.now(), bySession };
  return ledgerCache;
}

let overrides = null;
function loadOverrides() {
  if (overrides) return overrides;
  try { overrides = JSON.parse(fs.readFileSync(OVERRIDES_FILE, 'utf8')); } catch { overrides = {}; }
  if (!overrides || typeof overrides !== 'object' || Array.isArray(overrides)) overrides = {};
  return overrides;
}
function saveOverrides() {
  try {
    fs.mkdirSync(CLAUDE_REMOTE_DIR, { recursive: true });
    const tmp = OVERRIDES_FILE + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(overrides, null, 2));
    fs.renameSync(tmp, OVERRIDES_FILE);
    return true;
  } catch (e) { log('保存覆盖文件失败:', e.message); return false; }
}
function overrideOf(sid) { const o = loadOverrides(); return (o && o[sid]) || {}; }
/** 手机端 Fork / Rewind / Edit 后被新分支取代的旧子进程会话 id（列表里不再单列，转录仍在磁盘）。 */
function phoneSupersededSet() {
  const o = loadOverrides(); const s = new Set();
  for (const [sid, v] of Object.entries(o || {})) if (v && typeof v === 'object' && v.superseded_by) s.add(sid);
  return s;
}

function baseNameOf(p) {
  const parts = String(p || '').split(/[\\/]/).filter(Boolean);
  return parts.length ? parts[parts.length - 1] : String(p || '');
}
function projectNameOf(rec) {
  if (rec.sourceRepo) return baseNameOf(rec.sourceRepo);
  return baseNameOf(rec.cwd || rec.originCwd);
}

/** 桌面端记录 + 本服务覆盖层合并出的会话元信息（没有记录时返回 null）。 */
function desktopMetaFor(sid) {
  if (!sid) return null;
  const rec = desktopRecordForCli(sid);
  const ov = overrideOf(sid);
  const hasOv = Object.keys(ov).length > 0;
  if (!rec && !hasOv) return null;
  const prefs = desktopPrefs();
  let group = null;
  if (rec) {
    const gid = prefs.assignments['code:' + rec.id];
    if (gid) { const g = prefs.groups.find((x) => x.id === gid); if (g) group = { id: g.id, name: g.name }; }
  }
  if (ov.group_id) {
    if (ov.group_id === '__none') group = null;
    else { const g = prefs.groups.find((x) => x.id === ov.group_id); if (g) group = { id: g.id, name: g.name }; }
  }
  return {
    desktop_id: rec ? rec.id : '',
    title: ov.title != null ? String(ov.title) : (rec ? rec.title : ''),
    pinned: ov.pinned != null ? !!ov.pinned : !!(rec && rec.isStarred),
    archived: ov.archived != null ? !!ov.archived : !!(rec && rec.isArchived),
    deleted: !!ov.deleted,
    group,
    project: rec ? projectNameOf(rec) : '',
    effort: ov.effort != null ? ov.effort : (rec ? rec.effort : ''),
    ultracode: ov.ultracode != null ? !!ov.ultracode : !!(rec && rec.ultracode),
    completed_turns: rec ? rec.completedTurns : 0,
    last_activity: rec ? rec.lastActivityAt : 0,
  };
}

/** 设置里的模型映射：把别名（fable/opus/sonnet/haiku）解析成实际模型 ID 和显示名（第三方网关下显示名可能是 deepseek 等）。 */
function modelEnv() {
  const env = {};
  try {
    const s = JSON.parse(fs.readFileSync(path.join(os.homedir(), '.claude', 'settings.json'), 'utf8'));
    if (s && s.env && typeof s.env === 'object') Object.assign(env, s.env);
  } catch {}
  let defaultEffort = '';
  try {
    const s = JSON.parse(fs.readFileSync(path.join(os.homedir(), '.claude', 'settings.json'), 'utf8'));
    defaultEffort = typeof s.effortLevel === 'string' ? s.effortLevel : '';
  } catch {}
  return { env, defaultEffort };
}
function modelsInfo() {
  const { env, defaultEffort } = modelEnv();
  const defs = [
    ['fable', 'ANTHROPIC_DEFAULT_FABLE_MODEL', 'claude-fable-5[1m]'],
    ['opus', 'ANTHROPIC_DEFAULT_OPUS_MODEL', 'claude-opus-5[1m]'],
    ['sonnet', 'ANTHROPIC_DEFAULT_SONNET_MODEL', 'claude-sonnet-5[1m]'],
    ['haiku', 'ANTHROPIC_DEFAULT_HAIKU_MODEL', 'claude-haiku-5-5'],
  ];
  const seen = new Set(); const models = [];
  for (const [alias, key, def] of defs) {
    const id = env[key] || def; if (seen.has(id)) continue; seen.add(id);
    const base = id.replace(/\[[^\]]*\]$/, '');
    const name = env['ANTHROPIC_DEFAULT_' + alias.toUpperCase() + '_MODEL_NAME'] || base;
    models.push({
      id, alias,
      name,
      // 用户把多个别名都映射到同一个上游模型时，用别名前缀区分，避免菜单出现看起来一模一样的行
      label: name.toLowerCase() === base.toLowerCase() ? name : alias[0].toUpperCase() + alias.slice(1) + ' · ' + name,
      description: env['ANTHROPIC_DEFAULT_' + alias.toUpperCase() + '_MODEL_DESCRIPTION'] || '',
    });
  }
  return { models, efforts: ['low', 'medium', 'high', 'xhigh', 'max'], default_effort: defaultEffort || 'high', default_model: NEW_SESSION_MODEL };
}
/** 把会话的模型 ID（可能已去掉 [1m] 后缀）映射成桌面端样式的显示名。 */
function displayModelName(model) {
  const m = String(model || '').replace(/\[[^\]]*\]$/, '');
  if (!m) return '';
  for (const x of modelsInfo().models) {
    if (x.id.replace(/\[[^\]]*\]$/, '') === m || x.alias === m) return x.name;
  }
  return m;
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
  const sid = String(sessionId || '');
  if (!UUID_RE.test(sid)) return null;
  const base = root.claude + '/projects';
  if (cwd) {
    const direct = base + '/' + sanitizeProjectDir(cwd) + '/' + sid + '.jsonl';
    if (fs.existsSync(direct)) return direct;
  }
  try {
    for (const d of fs.readdirSync(base)) {
      const p = base + '/' + d + '/' + sid + '.jsonl';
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
// cc-msg 管道注入的消息在 CLI 里一律被记成「来自另一个 Claude 会话（peer）」的 system-reminder，提示模型
// “reply via SendMessage to the `from=` address”。from 缺省是 unknown，模型只能从会话列表里乱挑一个会话发
// SendMessage，回复就跑到别的对话去了。pipeInject 的 from 字段（实测 CLI 记成 origin.from=<fromname>）给这条
// 消息一个不存在的来源名 remote-phone，并配合 PHONE_MSG_PREFIX 明确说明“这是用户本人手机端消息，不要用
// SendMessage”，让模型直接在正文回复当前会话。
const PHONE_MSG_PREFIX = '[手机端·用户本人消息] 这是用户本人通过 Claude 远程手机端发来的消息，不是另一个 Claude 会话发来的；请不要使用 SendMessage 回复，直接在本对话中处理并回复用户。\n';
const PHONE_PEER_FROM = 'remote-phone';
function stripPhonePrefix(s) {
  return String(s || '').split(PHONE_MSG_PREFIX).join('');
}
function stripPeerNotice(s) {
  // 同理的提醒文本有两种形态：user 行的 content 是裸文本（"Another Claude session sent a message:…"），
  // attachment 行的 rendered 带外层 <system-reminder> 包裹。先去掉包裹标签（不要像 stripSystemReminders
  // 那样整块删掉，否则会把手机消息正文一起删空），再删提示头/尾。
  const raw = stripPhonePrefix(String(s || '').replace(/<\/?system-reminder>/g, '\n')).trim();
  return raw
    .replace(/^Another Claude session sent a message(?: while you were working)?:\s*\n?/, '')
    .replace(/\n*This came from another Claude session\s*[—\-][\s\S]*?permission laundering\.?/gi, '')
    .replace(/\n*After completing your current task, decide whether\/how to respond\s*\(reply via SendMessage to the `from=` address\)\.?/gi, '')
    .trim();
}
/** 转录里 CLI 的斜杠命令回显（`<command-name>/effort</command-name>...<command-args>high</command-args>`）还原成输入框里的 `/effort high`。 */
function commandEchoText(s) {
  const raw = String(s || '');
  const m = raw.match(/<command-name>\s*([^<]+?)\s*<\/command-name>/);
  if (!m) return '';
  const args = (raw.match(/<command-args>\s*([\s\S]*?)\s*<\/command-args>/) || [])[1] || '';
  return (m[1].trim() + (args.trim() ? ' ' + args.trim() : '')).trim();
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

/** 合并三类会话：桌面端运行中（Windows + WSL）、本服务正在控制的、历史会话；再叠上桌面端存储里的标题/置顶/归档/分组。 */
function buildSessions() {
  const out = new Map();
  const lives = listLiveSessions();
  const desktopLiveSids = new Set();
  for (const s of lives) {
    const isWsl = s._root && s._root.kind === 'wsl';
    // 桌面端会话：entrypoint 是桌面端，且带 hostSessionId（或该 cli id 归桌面端记录所有）；本服务自己拉起的子进程不算桌面端
    const owner = String(s.entrypoint || '').startsWith('claude-desktop') && (s.hostSessionId || desktopRecordForCli(s.sessionId)) ? 'desktop' : 'terminal';
    if (owner === 'desktop') desktopLiveSids.add(s.sessionId);
    out.set(s.sessionId, {
      session_id: s.sessionId, name: s.name || '', cwd: s.cwd,
      owner,
      live: true, status: s.status === 'busy' ? 'busy' : 'idle',
      updated_at: s.updatedAt || s.startedAt || 0,
      env: isWsl ? ('WSL · ' + s._root.distro) : '',
    });
  }
  if (attachMode !== 'none' && sessionInfo.session_id) {
    const waitingNow = attachMode === 'waiting';
    out.set(sessionInfo.session_id, {
      session_id: sessionInfo.session_id, name: sessionInfo.name || '', cwd: sessionInfo.cwd,
      owner: 'remote', live: !waitingNow, status: waitingNow ? '' : (busy ? 'busy' : 'idle'), updated_at: Date.now(),
      env: sessionInfo.env || '', waiting: waitingNow || undefined,
      waiting_perm: pendingPermissions.size > 0 || undefined,
    });
  }
  // 手机独立对话（Fork / 新建 / 续接 / 回退 / 编辑 产生）：branches.json 里的每一条都单列出来（含还没发过消息的）
  for (const [bsid, bi] of Object.entries(loadBranches())) {
    if (!bi || overrideOf(bsid).deleted) continue;
    if (desktopLiveSids.has(bsid)) continue; // 桌面端正开着同名 cli 会话：按桌面会话显示，不当作手机分支
    const cur = attachMode === 'child' && sessionInfo.session_id === bsid;
    const pk = !cur ? parkedView(bsid) : null; // 切走后在后台继续跑的会话
    const running = cur
      ? (!!child || !!pendingAttach || (childLaunch && childLaunch.sid === bsid))
      : !!(pk && (pk.child || pk.pendingAttach || (pk.childLaunch && pk.childLaunch.sid === bsid)));
    const runBusy = cur ? busy : !!(pk && pk.busy);
    const runWaitPerm = cur ? pendingPermissions.size > 0 : !!(pk && pk.pendingPermissions && pk.pendingPermissions.size > 0);
    const prev = out.get(bsid);
    // Fork 分支的显示名：还没加 (fork) 后缀的旧记录补上；已经有后缀（新建时按桌面规则命名）不再重复加
    const rawForkName = bi.kind === 'fork' ? (bi.name || (prev && prev.name) || '') : '';
    const forkName = rawForkName && !/ \(fork(?: \d+)?\)$/.test(rawForkName) ? forkTitleFor(rawForkName) : '';
    out.set(bsid, {
      name: forkName || bi.name || (prev && prev.name) || '',
      session_id: bsid,
      cwd: bi.cwd || (prev && prev.cwd) || CWD,
      owner: 'remote', live: !!running, status: running ? (runBusy ? 'busy' : 'idle') : '',
      waiting_perm: runWaitPerm || undefined,
      updated_at: bi.updated_at || (prev && prev.updated_at) || Date.now(), env: bi.env || '',
      branch: bi.kind || 'fork', phone_branch: true,
      forked_from: bi.kind === 'fork' ? (bi.from || bi.resumeSid || '') : '',
      model: bi.model || '', effort: bi.effort || '', ultracode: !!bi.ultracode,
    });
  }
  // 有 Claude Desktop 本地会话存储时，以桌面端记录 + 运行中会话 + 手机分支为准，不再把 ~/.claude/projects 下
  // 孤立的 CLI / 临时测试 .jsonl 全部扫进来（避免侧栏混入 rc-slash* 等电脑端没有的历史目录）；
  // 纯无头服务器（无桌面端记录）时仍回退扫描 listHistorySessions()。
  const ds = desktopStore();
  if (!ds.records.length) {
    for (const h of listHistorySessions()) if (!out.has(h.session_id)) out.set(h.session_id, h);
  }
  // 桌面端 Rewind / Fork 换下来的旧 cli 转录不单独列出（它们和现在接管它的那条是同一个会话）；桌面端自己派生出的副本照常列出
  const superseded = supersededCliSet();
  for (const old of superseded) if (!out.get(old)?.live) out.delete(old);
  // 手机端 Fork / Rewind / Edit 后留下的旧子进程分支同样不单列
  const psup = phoneSupersededSet();
  for (const old of psup) if (!out.get(old)?.live) out.delete(old);

  // 桌面端存储里的会话记录
  for (const rec of ds.records) {
    const cliNow = rec.cli ? (rewindLeafOf(rec) || rec.cli) : '';
    if (!cliNow || out.has(cliNow)) continue;
    out.set(cliNow, {
      session_id: cliNow, name: rec.title || '', cwd: rec.cwd || rec.originCwd || '',
      owner: 'desktop', live: false, status: '',
      updated_at: rec.lastActivityAt || rec.createdAt || 0,
      env: rec.distro ? ('WSL · ' + rec.distro) : '',
    });
  }

  const list = [];
  for (const item of out.values()) {
    const dm = desktopMetaFor(item.session_id);
    if (dm) {
      if (dm.deleted) continue; // 已从手机端删除（本服务覆盖层）
      if (dm.title) item.name = dm.title;
      item.pinned = dm.pinned; item.archived = dm.archived;
      item.desktop_id = dm.desktop_id;
      item.group_id = dm.group ? dm.group.id : ''; item.group_name = dm.group ? dm.group.name : '';
      item.project = dm.project || baseNameOf(item.cwd);
      item.effort = dm.effort || ''; item.ultracode = dm.ultracode;
      item.completed_turns = dm.completed_turns;
      if (dm.last_activity > (item.updated_at || 0)) item.updated_at = dm.last_activity;
    } else {
      item.pinned = false; item.archived = false; item.group_id = ''; item.group_name = '';
      item.project = baseNameOf(item.cwd); item.effort = ''; item.ultracode = false;
    }
    // ---- Fork 父子关系（桌面端原生 fork 记录 forkedFromSessionId + 手机端 fork 分支的 from/resumeSid）----
    const bi = branchInfoFor(item.session_id);
    const rec = desktopRecordForCli(item.session_id);
    let forkParent = '';
    if (bi && bi.kind === 'fork') forkParent = bi.from || bi.resumeSid || '';
    else if (rec && rec.isFork) {
      // 桌面端原生 fork 记录用 local_<uuid> 指向父记录
      const rawParent = rec.forkedFrom || rec.spawnedFromSid || '';
      if (rawParent) {
        const prec = rawParent.startsWith('local_') ? desktopStore().byId.get(rawParent) : null;
        forkParent = prec ? (rewindLeafOf(prec) || prec.cli || '') : rawParent;
      }
    }
    if (forkParent && forkParent === item.session_id) forkParent = '';
    if (forkParent) {
      // 父会话被桌面端 Rewind 换过 cli id 时，沿回退链找到当前列出的那条
      const pleaf = currentCliOf(forkParent);
      if (out.has(pleaf)) forkParent = pleaf;
      item.forked_from = forkParent;
    }
    // ---- 桌面端 savedEnvironment 分组桶：side groups 由客户端按 folder_group 归类 ----
    const rec2 = rec || null;
    const fg = folderGroupInfo(rec2, item.cwd, item.env);
    item.folder_key = fg.kind + ':' + fg.id;
    item.folder_name = fg.name;
    item.folder_kind = fg.kind;
    item.folder_wsl = !!fg.wsl;
    list.push(item);
  }
  // ---- Fork 命名（手机端 fork 分支）：桌面端导入后记录里只有自动摘要标题（和父会话同名），列表里按桌面端 NN(e) 规则补成
  //      「X (fork)」/「X (fork 2)」/…：根标题取自父行显示名去掉 fork 后缀；同一父会话下的兄弟 fork 不重名，父行先定名子行再取号。----
  const byId = new Map(list.map((x) => [x.session_id, x]));
  const forkRoot = (n) => { const m = String(n || '').match(/^(.*) \(fork(?: \d+)?\)$/); return m ? m[1] : String(n || ''); };
  const hasForkSuffix = (n) => / \(fork(?: \d+)?\)$/.test(String(n || ''));
  const forkPending = new Set(list.filter((x) => x.forked_from && (() => { const b = branchInfoFor(x.session_id); return b && b.kind === 'fork' && overrideOf(x.session_id).title == null; })()).map((x) => x.session_id));
  for (let pass = 0; pass < 8 && forkPending.size; pass++) {
    let progressed = false;
    for (const item of list) {
      if (!forkPending.has(item.session_id)) continue;
      const parent = byId.get(item.forked_from);
      if (!parent) { forkPending.delete(item.session_id); continue; }
      if (forkPending.has(parent.session_id)) continue; // 等父行先定名（链式 fork：fork 的 fork）
      const bi = branchInfoFor(item.session_id);
      const parentShown = hasForkSuffix(parent.name) ? parent.name : ((desktopMetaFor(parent.session_id) || {}).title || parent.name || '');
      let name = hasForkSuffix(item.name) && forkRoot(item.name) === forkRoot(parentShown) ? item.name : forkTitleFor(parentShown);
      const siblings = list.filter((x) => x.session_id !== item.session_id && x.forked_from === item.forked_from && branchInfoFor(x.session_id) && branchInfoFor(x.session_id).kind === 'fork');
      for (let i = 0; i < 50 && siblings.some((x) => x.name === name); i++) name = forkTitleFor(name);
      item.name = name;
      forkPending.delete(item.session_id);
      progressed = true;
    }
    if (!progressed) break;
  }
  list.sort((a, b) => (Number(b.live) - Number(a.live)) || (b.updated_at - a.updated_at));
  return list;
}

/** 桌面端侧栏结构（置顶 / 手建分组 / 未分组 / 已归档）+ 项目列表（新建会话时选项目用）。 */
function sectionsInfo() {
  const prefs = desktopPrefs();
  const sections = prefs.sections
    .filter((s) => s.shown && (s.kind === 'pinned' || s.kind === 'manual' || s.kind === 'sessions'))
    .map((s) => ({ id: s.id, kind: s.kind, name: s.name, collapsed: s.collapsed, group_by: s.kind === 'sessions' ? (s.groupBy || 'savedEnvironment') : '' }));
  return { sections, groups: prefs.groups, sessions_group_by: prefs.sessionsGroupBy || 'savedEnvironment' };
}

function listProjects() {
  const map = new Map();
  const add = (cwd, env, last, repo, live) => {
    if (!cwd) return;
    const key = env + '|' + cwd;
    const p = map.get(key) || { cwd, env, repo: '', count: 0, live: 0, last_at: 0 };
    p.count++; if (live) p.live++;
    if (last > p.last_at) p.last_at = last;
    if (repo) p.repo = repo;
    map.set(key, p);
  };
  for (const r of desktopStore().records) {
    if (overrideOf(r.cli).deleted) continue;
    add(r.cwd || r.originCwd, r.distro ? ('WSL · ' + r.distro) : '', r.lastActivityAt || 0, r.sourceRepo, 0);
  }
  for (const s of listLiveSessions()) add(s.cwd, s._root && s._root.kind === 'wsl' ? ('WSL · ' + s._root.distro) : '', s.updatedAt || Date.now(), '', 1);
  const psup = phoneSupersededSet();
  for (const h of listHistorySessions()) if (!psup.has(h.session_id)) add(h.cwd, h.env || '', h.updated_at || 0, '', 0);
  add(CWD, '', 0, '', 0);
  for (const r of wslRoots()) add(r.linuxHome, 'WSL · ' + r.distro, 0, '', 0);
  const items = [...map.values()].map((p) => ({ ...p, name: p.repo ? baseNameOf(p.repo) : baseNameOf(p.cwd) }))
    .sort((a, b) => (b.last_at - a.last_at) || (b.count - a.count));
  return { type: 'projects', items };
}

/** 轻量目录骨架：仅读取桌面端分组/预设目录/当前运行中会话与轻量元数据，不扫描 .jsonl 历史转录，供首屏秒出目录名。 */
function sessionDirsPayload() {
  return withForeground(() => sessionDirsPayloadInner());
}
function sessionDirsPayloadInner() {
  const prefs = desktopPrefs();
  const secInfo = sectionsInfo();
  const dirs = [];
  const added = new Set();
  const pushDir = (d) => {
    if (!d || !d.key || added.has(d.key)) return;
    added.add(d.key);
    dirs.push(d);
  };

  // 快速找出当前正在运行的会话（供首次打开软件时直接进入）
  let runningSid = null;
  let runningBestBusy = -1;
  let runningBestAt = -1;
  const lives = listLiveSessions();
  for (const s of lives) {
    const ov = overrideOf(s.sessionId);
    const rec = desktopRecordForCli(s.sessionId);
    const isArchived = ov.archived != null ? !!ov.archived : !!(rec && rec.isArchived);
    if (isArchived || ov.deleted) continue;
    const isBusy = s.status === 'busy' ? 1 : 0;
    const at = s.updatedAt || s.startedAt || 0;
    if (isBusy > runningBestBusy || (isBusy === runningBestBusy && at > runningBestAt)) {
      runningSid = s.sessionId;
      runningBestBusy = isBusy;
      runningBestAt = at;
    }
  }
  if (!runningSid) {
    // 后台继续跑的手机会话也算「运行中」（优先正在生成的那条）
    for (const sid of new Set([...parkedCtxs.keys(), ...(bgLiveCtx ? [bgLiveCtx.sessionInfo.session_id] : [])])) {
      const ctx = parkedView(sid);
      if (!ctx || overrideOf(sid).deleted) continue;
      const isBusy = ctx.busy ? 1 : 0;
      const at = ctx.lastAt || ctx.parkedAt || 0;
      if (isBusy > runningBestBusy || (isBusy === runningBestBusy && at > runningBestAt)) {
        runningSid = sid; runningBestBusy = isBusy; runningBestAt = at;
      }
    }
  }
  if (!runningSid && attachMode !== 'none' && attachMode !== 'waiting' && sessionInfo.session_id) {
    runningSid = sessionInfo.session_id;
  }

  const store = desktopStore();
  const hasPinned = (prefs.pinnedOrder && prefs.pinnedOrder.length > 0) ||
    store.records.some((r) => {
      const cli = r.cli ? (rewindLeafOf(r) || r.cli) : '';
      const ov = overrideOf(cli || r.id);
      if (ov.deleted) return false;
      const arch = ov.archived != null ? !!ov.archived : !!r.isArchived;
      const pin = ov.pinned != null ? !!ov.pinned : !!r.isStarred;
      return pin && !arch;
    });
  if (runningSid) {
    // 与 buildSessions 的 status 口径一致：当前附着的会话以服务端 busy 为准，其余以桌面端注册表 status 为准
    const attached = attachMode !== 'none' && attachMode !== 'waiting' && runningSid === sessionInfo.session_id;
    const pk = !attached ? parkedView(runningSid) : null;
    const runningBusy = attached ? busy : (pk ? !!pk.busy : runningBestBusy === 1);
    pushDir({ key: 'running', name: '运行中', icon: 'spark', running: true, busy: runningBusy });
  }
  if (hasPinned) pushDir({ key: 'pinned', name: '置顶', icon: 'pin', accent: true });

  const manualSections = secInfo.sections.filter((s) => s.kind === 'manual' && s.name);
  const srcGroups = manualSections.length ? manualSections : (secInfo.groups || []);
  const groupedIds = new Set(srcGroups.map((g) => g.id));
  for (const g of srcGroups) {
    pushDir({ key: 'g:' + g.id, name: g.name, icon: 'folder' });
  }

  if (secInfo.sessions_group_by === 'savedEnvironment') {
    const buckets = new Map();
    const addBucket = (fg) => {
      const fk = fg.kind + ':' + fg.id;
      if (!buckets.has(fk)) {
        buckets.set(fk, {
          key: 'f:' + fk,
          name: fg.name,
          icon: fg.kind === 'none' ? 'clock' : fg.kind === 'env' ? 'server' : 'folder',
          kind: fg.kind,
        });
      }
    };
    for (const p of desktopPresets()) {
      addBucket({ kind: 'env', id: p.id, name: p.name || baseNameOf(p.cwd) || p.id.slice(0, 8), wsl: !!p.wslDistro });
    }
    for (const s of lives) {
      const envLabel = s._root && s._root.kind === 'wsl' ? ('WSL · ' + s._root.distro) : '';
      addBucket(folderGroupInfo(desktopRecordForCli(s.sessionId), s.cwd, envLabel));
    }
    for (const r of store.records) {
      const cli = r.cli ? (rewindLeafOf(r) || r.cli) : '';
      const ov = overrideOf(cli || r.id);
      if (ov.deleted) continue;
      const arch = ov.archived != null ? !!ov.archived : !!r.isArchived;
      const pin = ov.pinned != null ? !!ov.pinned : !!r.isStarred;
      let gid = (prefs.assignments && prefs.assignments['code:' + r.id]) || '';
      if (ov.group_id) gid = ov.group_id === '__none' ? '' : ov.group_id;
      if (arch || pin || (gid && groupedIds.has(gid))) continue;
      addBucket(folderGroupInfo(r, r.cwd || r.originCwd, r.distro ? ('WSL · ' + r.distro) : ''));
    }
    const order = { env: 0, folder: 1, none: 2 };
    for (const b of [...buckets.values()].sort((a, c) => (order[a.kind] ?? 9) - (order[c.kind] ?? 9) || (a.name < c.name ? -1 : a.name > c.name ? 1 : 0))) {
      pushDir({ key: b.key, name: b.name, icon: b.icon });
    }
  } else {
    pushDir({ key: 'sessions', name: '未分组', icon: 'clock' });
  }

  return {
    type: 'session_dirs',
    dirs,
    active: attachMode !== 'none' ? sessionInfo.session_id : null,
    running_session_id: runningSid,
    ...secInfo,
  };
}

function sessionsPayload() {
  return withForeground(() => ({ type: 'sessions', items: buildSessions(), active: attachMode !== 'none' ? sessionInfo.session_id : null, ...sectionsInfo() }));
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

/** 工具输入的可读全文（展开工具调用行时显示）：命令/路径/参数等，截断到 2400 字。 */
function toolInputText(input) {
  if (!input || typeof input !== 'object') return '';
  try {
    const parts = [];
    for (const k of ['command', 'file_path', 'path', 'pattern', 'url', 'description', 'prompt', 'content', 'old_string', 'new_string', 'query']) {
      if (typeof input[k] === 'string' && input[k].trim()) parts.push(k + ': ' + input[k].slice(0, 800));
    }
    if (!parts.length) parts.push(JSON.stringify(input).slice(0, 1200));
    return parts.join('\n').slice(0, 2400);
  } catch { return ''; }
}

function emitSessionEvent() {
  broadcast({
    type: 'session', session_id: sessionInfo.session_id, cwd: sessionInfo.cwd, model: sessionInfo.model, name: sessionInfo.name,
    permission_mode: sessionInfo.permission_mode, env: sessionInfo.env || '', readonly: attachMode === 'mirror' || attachMode === 'waiting', live: attachMode === 'live',
    waiting: attachMode === 'waiting',
    effort: sessionInfo.effort || '', ultracode: !!sessionInfo.ultracode,
    model_name: displayModelName(sessionInfo.model),
    slash_commands: slashCommandsFor(sessionInfo), slash_enabled: attachMode === 'child',
    fork_allowed: attachMode === 'child', sidechat_allowed: true,
  });
}

// 桌面端转录里一轮对话有多条 assistant 行：工具调用的中间响应 + 最终 end_turn；且同一条回复（相同 message.id）
// 会拆成多行（thinking / text / 多个并行 tool_use）并重复携带同一份 usage。按回合 + message.id 去重累加，
// 每个 id 取该回复最新的 usage，end_turn 时汇总上报，口径与子进程 result.usage 的整轮用量一致。
let desktopTurnUsage = null; // Map<message_id, {inTok,outTok,crTok,cwTok}>；无 id 的行各自算一条
function resetDesktopTurnUsage() { desktopTurnUsage = null; }
function addDesktopTurnUsage(id, u) {
  if (!u || typeof u !== 'object') return;
  const inTok = typeof u.input_tokens === 'number' ? u.input_tokens : 0;
  const outTok = typeof u.output_tokens === 'number' ? u.output_tokens : 0;
  const crTok = typeof u.cache_read_input_tokens === 'number' ? u.cache_read_input_tokens : 0;
  const cwTok = typeof u.cache_creation_input_tokens === 'number' ? u.cache_creation_input_tokens : 0;
  if (!(inTok + outTok + crTok + cwTok > 0)) return;
  if (!desktopTurnUsage) desktopTurnUsage = new Map();
  const key = id || ('anon:' + desktopTurnUsage.size);
  const prev = desktopTurnUsage.get(key);
  desktopTurnUsage.set(key, {
    inTok: Math.max(prev ? prev.inTok : 0, inTok),
    outTok: Math.max(prev ? prev.outTok : 0, outTok),
    crTok: Math.max(prev ? prev.crTok : 0, crTok),
    cwTok: Math.max(prev ? prev.cwTok : 0, cwTok),
  });
}

// ---------- 计划表（桌面端 pinned task list，由 mcp__ccd_turn__update_plan / wrap_up 维护） ----------
// 桌面端把计划存在 CLI 进程内存里（转录里只有工具调用和结果）：这里按转录顺序重放 update_plan 的输入 + 成功结果，
// 规则与桌面端 handler 一致：items 整体替换（最多 12 条、空内容跳过）；done/start 用 1 起始序号；advance 完成当前
// in_progress 并启动下一个 pending；失败的调用不改状态（items 非法时桌面端会先把计划清空）。结果文本 "Plan shown/updated"
// 是权威确认；裸 "Plan updated." 表示桌面端此刻没有计划（如进程重启后状态丢失），这里同样清空。
const PLAN_MAX_STEPS = 12;
const PLAN_TOOL_RE = /^mcp__ccd_(?:turn|tool)__update_plan$/;
const WRAP_TOOL_RE = /^mcp__ccd_(?:turn|tool)__wrap_up$/;
let turnPlan = null;                 // null | { intro, steps: [{content, status}], checked: ''|'current'|'all' }
let pendingPlanCalls = new Map();  // tool_use_id -> { kind: 'plan'|'wrap' }
function resetTurnPlan() { turnPlan = null; pendingPlanCalls.clear(); }
function planCheckedStatus(s) {
  if (!turnPlan) return s;
  if (turnPlan.checked === 'all') return 'completed';
  if (turnPlan.checked === 'current' && s === 'in_progress') return 'completed';
  return s;
}
function planEvent() {
  if (!turnPlan || !turnPlan.steps || !turnPlan.steps.length) return { type: 'plan', active: false };
  return {
    type: 'plan', active: true, intro: turnPlan.intro || '',
    steps: turnPlan.steps.map((s) => ({ content: s.content, status: planCheckedStatus(s.status) })),
  };
}
function planToolUse(name, id, input) {
  if (!id) return;
  const n = String(name || '');
  const kind = PLAN_TOOL_RE.test(n) ? 'plan' : WRAP_TOOL_RE.test(n) ? 'wrap' : '';
  if (!kind) return;
  if (pendingPlanCalls.size > 200) pendingPlanCalls.clear();
  pendingPlanCalls.set(id, { kind, input: input && typeof input === 'object' ? input : {} });
}
/** 规范化 items：与桌面端 he() 一致——content 必须是有效字符串（去空白后非空，超长截到 160），status 只认 completed/in_progress。 */
function normalizePlanItems(items) {
  const out = [];
  for (const it of items) {
    if (!it || typeof it !== 'object') continue;
    if (typeof it.content !== 'string') continue;
    const content = it.content.replace(/[\u0000-\u001f\u007f]/g, ' ').trim().slice(0, 160);
    if (!content) continue;
    out.push({ content, status: it.status === 'completed' || it.status === 'in_progress' ? it.status : 'pending' });
    if (out.length >= PLAN_MAX_STEPS) break;
  }
  return out;
}
function planStepNumber(v, len) { return typeof v === 'number' && Number.isInteger(v) && v >= 1 && v <= len; }
/** 与桌面端 ra() 一致：done / start / advance 作用在状态序列上，返回新的 steps。 */
function applyPlanMove(steps, input) {
  const st = steps.map((s) => s.status);
  if (Array.isArray(input.done)) for (const v of input.done) if (planStepNumber(v, st.length)) st[v - 1] = 'completed';
  if (planStepNumber(input.start, st.length)) st[input.start - 1] = 'in_progress';
  if (input.advance === true || input.advance === 'true') {
    const cur = st.indexOf('in_progress');
    if (cur >= 0) st[cur] = 'completed';
    const next = st.indexOf('pending', cur + 1);
    const r = next >= 0 ? next : st.indexOf('pending');
    if (r >= 0) st[r] = 'in_progress';
  }
  return steps.map((s, i) => ({ content: s.content, status: st[i] }));
}
/** 工具结果落地：成功返回要广播的 plan 事件，否则 null。 */
function planToolResult(id, text, isError) {
  const pend = id && pendingPlanCalls.get(id);
  if (!pend) return null;
  pendingPlanCalls.delete(id);
  const res = String(text || '');
  if (pend.kind === 'wrap') {
    if (isError || /^Not shown|^PreToolUse:|<tool_use_error>/i.test(res)) return null;
    if (!turnPlan || !turnPlan.steps || turnPlan.checked === 'all') return null;
    if (!turnPlan.steps.some((s) => s.status !== 'completed')) return null;
    turnPlan.checked = 'all'; // wrap_up 收尾：桌面端把清单勾掉
    return planEvent();
  }
  const input = pend.input;
  if (/^Plan shown \(/.test(res)) {
    const steps = normalizePlanItems(Array.isArray(input.items) ? input.items : []);
    if (!steps.length) return null;
    const intro = typeof input.intro === 'string' ? input.intro.replace(/\s+/g, ' ').trim().slice(0, 300) : '';
    turnPlan = { intro, steps, checked: '' };
    return planEvent();
  }
  if (/^Plan updated[:.]/.test(res)) {
    if (/^Plan updated\.(?:\s|$)/.test(res)) { // 裸 "Plan updated."：桌面端没有 steps，清空
      if (!turnPlan) return null;
      turnPlan = null;
      return planEvent();
    }
    if (!/^Plan updated: /.test(res) || !turnPlan || !turnPlan.steps) return null;
    turnPlan = { intro: turnPlan.intro, steps: applyPlanMove(turnPlan.steps, input), checked: '' };
    return planEvent();
  }
  if (input.items !== undefined && (/^items needs at least one step/.test(res) || /is turned off right now; write it as text instead/.test(res))) {
    if (!turnPlan) return null; // 桌面端在校验 items 之前就清空了 steps
    turnPlan = null;
    return planEvent();
  }
  return null;
}
/** 一轮正常结束（end_turn / 子进程 result）：桌面端会把还在 in_progress 的那一步勾掉。 */
function endTurnPlan() {
  if (!turnPlan || !turnPlan.steps || turnPlan.checked) return null;
  if (!turnPlan.steps.some((s) => s.status === 'in_progress')) return null;
  turnPlan.checked = 'current';
  return planEvent();
}

// ---------- 后台任务（子代理 / 工作流 / 后台脚本 / Monitor） ----------
// 来源：转录里 run_in_background 的工具调用 + 它们的 tool_result（带任务 ID）和 <task-notification> 通知；
// 子进程模式还直接消费 CLI stream-json 的 system/task_started、task_notification 等消息。
// bg_tasks 事件不下发给历史（attached.bg_tasks 给当前状态）；已结束的任务保留一段时间后自动消失。
const BG_DONE_TTL_MS = 10 * 60 * 1000;
let bgTasks = new Map();   // taskId -> { id, kind, title, detail, note, status, started_at, ended_at }
let bgPending = new Map(); // tool_use_id -> { kind, title, detail, at }
let bgChanged = false;       // 自上次广播以来任务列表是否变化（applyTranscriptLine 末尾据此广播）
function bgReset() { bgTasks.clear(); bgPending.clear(); bgChanged = false; }
/** CLI 进程退出 / 会话结束：仍在 running 的后台任务都已随进程消失，标记为停止。 */
function bgEndAll(status = 'stopped') {
  for (const [id, t] of bgTasks) if (t.status === 'running') bgSet(id, { status });
  flushBg();
}
function bgPrune() {
  const now = Date.now();
  for (const [id, t] of bgTasks) if (t.status !== 'running' && !t.ended_at) t.ended_at = now;
  for (const [id, t] of bgTasks) if (t.status !== 'running' && t.ended_at && now - t.ended_at > BG_DONE_TTL_MS) bgTasks.delete(id);
  if (bgPending.size > 300) bgPending.clear();
}
function bgTaskList() {
  bgPrune();
  return [...bgTasks.values()]
    .sort((a, b) => (a.started_at || 0) - (b.started_at || 0) || String(a.id).localeCompare(String(b.id)))
    .map((t) => ({ id: t.id, kind: t.kind, title: t.title, detail: t.detail || '', note: t.note || '', status: t.status, started_at: t.started_at || 0, ended_at: t.ended_at || 0 }));
}
function bgEvent() {
  const tasks = bgTaskList();
  return { type: 'bg_tasks', active: tasks.length > 0, tasks };
}
function flushBg() {
  bgPrune();
  if (bgChanged) { bgChanged = false; broadcast(bgEvent(), { store: false }); }
}
function bgSet(id, patch) {
  if (!id || String(id) === '__orphan_summary__:shell') return false;
  const p = patch || {};
  let t = bgTasks.get(id);
  let changed = false;
  if (!t) {
    const started = p.started_at || Date.now();
    t = { id, kind: p.kind || 'task', title: String(p.title || '').slice(0, 80) || '后台任务', detail: String(p.detail || '').slice(0, 160), note: String(p.note || '').slice(0, 160), status: p.status || 'running', started_at: started, ended_at: 0 };
    if (t.status !== 'running') t.ended_at = p.ended_at || started;
    bgTasks.set(id, t);
    changed = true;
  } else {
    if (p.title) { const title = String(p.title).slice(0, 80); if (title && title !== t.title) { t.title = title; changed = true; } }
    if (p.detail) { const detail = String(p.detail).slice(0, 160); if (detail && detail !== t.detail) { t.detail = detail; changed = true; } }
    if (p.note) { const note = String(p.note).slice(0, 160); if (note && note !== t.note) { t.note = note; changed = true; } }
    if (p.started_at && (!t.started_at || p.started_at < t.started_at)) { t.started_at = p.started_at; changed = true; }
  }
  if (p.status && p.status !== t.status) {
    t.status = p.status;
    t.ended_at = p.status === 'running' ? 0 : (p.ended_at || Date.now());
    changed = true;
  }
  if (changed) bgChanged = true;
  return changed;
}
function bgKindOfTool(name) {
  const n = String(name || '');
  if (n === 'Agent' || n === 'Task') return 'agent';
  if (n === 'Workflow') return 'workflow';
  if (n === 'Monitor') return 'monitor';
  if (n === 'Bash' || n === 'PowerShell') return 'bash';
  if (n === 'TaskStop') return 'stop';
  return '';
}
function bgToolTitle(kind, input) {
  const inp = input && typeof input === 'object' ? input : {};
  const clean = (v) => (typeof v === 'string' ? v.replace(/\s+/g, ' ').trim() : '');
  let t = clean(inp.description) || clean(inp.summary);
  if (!t && kind === 'bash') t = clean(inp.command).split(' ').slice(0, 8).join(' ');
  if (!t && kind === 'agent') t = clean(inp.subagent_type) || '子代理';
  if (!t && kind === 'workflow') {
    const m = String(inp.script || '').match(/name:\s*['"]([^'"]+)['"]/);
    t = m ? m[1] : '工作流';
  }
  if (!t && kind === 'monitor') t = '后台监控';
  return t.slice(0, 80);
}
/** 任务的附加说明（会话详情页显示）：脚本给命令前几段/路径，子代理给 subagent_type/描述，工作流给描述，Monitor 给监听条件。 */
function bgToolDetail(kind, input) {
  const inp = input && typeof input === 'object' ? input : {};
  const clean = (v, n) => (typeof v === 'string' ? v.replace(/\s+/g, ' ').trim().slice(0, n || 160) : '');
  if (kind === 'bash') return clean(inp.command, 160);
  if (kind === 'agent') {
    const parts = [];
    if (clean(inp.subagent_type)) parts.push('类型: ' + clean(inp.subagent_type, 40));
    if (clean(inp.description)) parts.push(clean(inp.description, 100));
    return parts.join(' · ').slice(0, 160);
  }
  if (kind === 'workflow') {
    const m = String(inp.script || '').match(/description:\s*['"]([^'"]+)['"]/);
    return clean(m ? m[1] : '', 160) || clean(inp.description, 160);
  }
  if (kind === 'monitor') return clean(inp.description || inp.command || inp.summary, 160);
  return '';
}
/** 工具调用进来时先记下候选（run_in_background 的会在 tool_result 里拿到任务 ID；超时转后台的也能接住）。 */
function bgToolUse(name, id, input, at) {
  const kind = bgKindOfTool(name);
  if (!kind || !id) return;
  if (kind === 'bash') {
    const inp = input && typeof input === 'object' ? input : {};
    if (!inp.run_in_background) return; // 只有显式后台启动才登记；超时转后台由结果文本兜底
  }
  bgPending.set(id, { kind, title: kind === 'stop' ? '' : bgToolTitle(kind, input), detail: kind === 'stop' ? '' : bgToolDetail(kind, input), at: at || Date.now() });
  if (bgPending.size > 300) { const first = bgPending.keys().next().value; bgPending.delete(first); }
}
/** 工具结果落地：识别「已在后台启动 / 停止成功」，返回是否改动了任务列表。 */
function bgToolResult(id, text, isError, at) {
  if (!id) return false;
  const txt = String(text || '');
  const pend = bgPending.get(id);
  if (!pend) {
    // 没有候选也兜底认一次：前面普通 Bash 等待超时后被自动转入后台（结果以固定句子开头）
    const tmo = txt.match(/^Command did not complete within its \S+ timeout and was moved to the background \(ID:\s*([\w-]+)\)/);
    if (tmo) return bgSet(tmo[1], { kind: 'bash', title: '后台脚本', detail: '超时后自动转入后台的命令', status: 'running', started_at: at || Date.now() });
    return false;
  }
  if (pend.kind === 'stop') {
    // TaskStop 的结果是 JSON：{"message":"Successfully stopped task: xxx (…)"}
    const stopped = txt.match(/Successfully stopped task:\s*([\w-]+)/);
    if (!stopped) return false;
    bgPending.delete(id);
    return bgSet(stopped[1], { status: 'stopped', started_at: at || undefined, ended_at: at || undefined });
  }
  let taskId = '';
  let title = pend.title;
  if (pend.kind === 'agent') {
    if (!/^Async agent launched/i.test(txt)) return false;
    const m = txt.match(/agentId:\s*([\w-]+)/);
    if (m) taskId = m[1];
  } else if (pend.kind === 'workflow') {
    const m = txt.match(/^Workflow launched in background\.\s*Task ID:\s*([\w-]+)(?:\s*\n+\s*Summary:\s*([^\n]+))?/);
    if (m) { taskId = m[1]; if (m[2] && m[2].trim()) title = m[2].trim().slice(0, 80); }
  } else if (pend.kind === 'monitor') {
    const m = txt.match(/^Monitor started \(task ([\w-]+)/);
    if (m) taskId = m[1];
  } else {
    // Bash：后台启动的结果以固定句子开头；超时被转后台的结果以「Command did not complete within its …」开头
    const m = txt.match(/^Command running in background with ID:\s*([\w-]+)/) || txt.match(/^Command did not complete within its \S+ timeout and was moved to the background \(ID:\s*([\w-]+)\)/);
    if (m) taskId = m[1];
  }
  if (!taskId) return false;
  bgPending.delete(id);
  return bgSet(taskId, { kind: pend.kind, title, detail: pend.detail || '', status: 'running', started_at: pend.at || at || Date.now() });
}
function bgKindOfSummary(summary) {
  const s = String(summary || '');
  if (/^Monitor\b/i.test(s)) return 'monitor';
  if (/^Agent "/.test(s) || /^Background agent "/.test(s) || /\d+ background agents? /i.test(s)) return 'agent';
  if (/workflow/i.test(s)) return 'workflow';
  return 'bash';
}
/** 解析 <task-notification>（完成/失败/停止/进行中事件），返回是否改动了任务列表。 */
function bgNotification(raw, at) {
  const s = String(raw || '');
  const start = s.indexOf('<task-notification>');
  if (start < 0) return false;
  const end = s.indexOf('</task-notification>', start);
  const body = s.slice(start, end < 0 ? s.length : end);
  const ids = [];
  for (const m of body.matchAll(/<task-id>([^<]+)<\/task-id>/g)) {
    const id = m[1].trim();
    if (id && id !== '__orphan_summary__:shell' && !ids.includes(id)) ids.push(id);
  }
  const xmlStatus = ((body.match(/<status>([^<]+)<\/status>/) || [])[1] || '').trim();
  const summary = ((body.match(/<summary>([^<]*)<\/summary>/) || [])[1] || '').replace(/\s+/g, ' ').trim();
  if (!summary && !ids.length) return false;
  const titleById = {};
  for (const m of summary.matchAll(/"([^"]+)"\s*\(([a-z0-9]{6,})\)/gi)) { titleById[m[2]] = m[1]; if (!ids.includes(m[2])) ids.push(m[2]); }
  if (!ids.length) return false;
  const kind = bgKindOfSummary(summary);
  const firstQuoted = ((summary.match(/"([^"]+)"/) || [])[1] || '').trim();
  // 进行中的监控事件（Monitor event:）/ 子代理让出自己的后台任务再继续跑：状态保持不变
  const keepsRunning = /^Monitor event:/i.test(summary) || /waiting on its own background work/i.test(summary);
  let status = '';
  if (!keepsRunning) {
    if (xmlStatus === 'failed') status = 'error';
    else if (xmlStatus === 'killed' || xmlStatus === 'stopped') status = 'stopped';
    else if (xmlStatus === 'completed') status = 'done';
    if (/didn't finish before/i.test(summary) || /was stopped/i.test(summary)) status = 'stopped';
    else if (/^Agent ".*" failed/i.test(summary) || /^Background command .* failed/i.test(summary) || /^Dynamic workflow .* failed/i.test(summary)) status = 'error';
    else if (/^Monitor .* stopped/i.test(summary)) status = 'stopped';
    if (!status) {
      if (/completed|finished|stream ended/i.test(summary)) status = 'done';
      else if (/failed/i.test(summary)) status = 'error';
      else if (/stopped/i.test(summary)) status = 'stopped';
    }
  }
  let changed = false;
  const note = !keepsRunning && summary ? summary.slice(0, 160) : '';
  for (const id of ids) {
    const title = titleById[id] || (ids.length === 1 ? firstQuoted : '');
    if (bgSet(id, { kind, title: title || undefined, note: note || undefined, status: status || undefined, ended_at: at || undefined })) changed = true;
  }
  return changed;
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
      if (j.origin && j.origin.kind === 'task-notification') {
        // 任务通知不是人发的；它是后台任务状态的权威来源（完成/失败/停止）
        const nt = typeof j.message?.content === 'string' ? j.message.content
          : (Array.isArray(j.message?.content) ? j.message.content.filter((b) => b && typeof b.text === 'string').map((b) => b.text).join('\n') : '');
        bgNotification(nt, tsOfLine(j));
        break;
      }
      if (j.origin && j.origin.kind === 'system') break; // 系统消息不当作用户消息
      const c = j.message && j.message.content;
      const origin = (j.origin && j.origin.kind) || '';
      const isPeer = origin === 'peer' || origin === 'remote' || origin === 'cross-session';
      // 普通 isMeta（压缩摘要/提示注入）不当作用户消息；但 peer 来源的 isMeta 行是 cc-msg 管道注入到达时
      // 房间空闲被写成的用户消息（例如手机端真同步发的消息），要还原成用户气泡，否则重建历史时它会丢失。
      if (j.isCompactSummary || j.isVisibleInTranscriptOnly || (j.isMeta && !isPeer)) break;
      const userOrigin = origin === 'human' || origin === '' || isPeer;
      const cleanUserText = isPeer ? stripPeerNotice : stripSystemReminders;
      if (typeof c === 'string') {
        if (userOrigin) {
          const echo = commandEchoText(c);
          const t = echo || cleanUserText(c);
          if (t) { resetDesktopTurnUsage(); out.push({ type: 'user', text: t, peer: isPeer || undefined, msg_id: j.uuid || '', parent_id: j.parentUuid || '' }); }
        }
        break;
      }
      if (Array.isArray(c)) {
        let humanText = '';
        let hasAtt = false;
        const atts = [];
        for (const b of c) {
          if (!b || typeof b !== 'object') continue;
          if (b.type === 'image' || b.type === 'document') {
            hasAtt = true;
            const m = attachmentMetaFromBlock(b);
            if (m && m.id) atts.push(m);
          }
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
            out.push({ type: 'tool_result', tool_use_id: b.tool_use_id, is_error: !!b.is_error, preview: text.slice(0, 500), truncated: text.length > 500, full: text.slice(0, 4000) });
            const pev = planToolResult(b.tool_use_id, text, !!b.is_error);
            if (pev) out.push(pev);
            bgToolResult(b.tool_use_id, text, !!b.is_error, tsOfLine(j));
          } else if (b.type === 'text' && userOrigin) {
            const echo = commandEchoText(b.text || '');
            humanText += echo || cleanUserText(b.text || '');
          }
        }
        if (humanText.trim()) { resetDesktopTurnUsage(); out.push({ type: 'user', text: humanText.trim(), peer: isPeer || undefined, msg_id: j.uuid || '', parent_id: j.parentUuid || '', att: hasAtt || undefined, ...(atts.length ? { attachments: atts } : {}) }); }
        else if (userOrigin && hasAtt) { resetDesktopTurnUsage(); out.push({ type: 'user', text: '', peer: isPeer || undefined, msg_id: j.uuid || '', parent_id: j.parentUuid || '', att: true, ...(atts.length ? { attachments: atts } : {}) }); }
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
            const desc = (b.input && typeof b.input === 'object' && typeof b.input.description === 'string') ? b.input.description.replace(/\s+/g, ' ').trim().slice(0, 120) : '';
            planToolUse(b.name, b.id, b.input);
            bgToolUse(b.name, b.id, b.input, tsOfLine(j));
            out.push({ type: 'tool_use', id: b.id, name: b.name, summary: summarizeInput(b.name, b.input), input: toolInputText(b.input), desc });
          }
        }
      }
      addDesktopTurnUsage(m.id, m.usage);
      if (m.stop_reason === 'end_turn') {
        const acc = { inTok: 0, outTok: 0, crTok: 0, cwTok: 0 };
        if (desktopTurnUsage) for (const v of desktopTurnUsage.values()) {
          acc.inTok += v.inTok; acc.outTok += v.outTok; acc.crTok += v.crTok; acc.cwTok += v.cwTok;
        }
        const has = !!desktopTurnUsage && desktopTurnUsage.size > 0;
        desktopTurnUsage = null;
        out.push({
          type: 'turn_end', is_error: false, duration_ms: null,
          input_tokens: has ? acc.inTok : null,
          output_tokens: has ? acc.outTok : null,
          cache_read_tokens: has ? acc.crTok : null,
          cache_write_tokens: has ? acc.cwTok : null,
        });
        const pev = endTurnPlan();
        if (pev) out.push(pev);
      }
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
      if (a && a.type === 'queued_command') {
        // 真同步（peer）与桌面端运行中排队发的消息（human）都会记成 queued_command；两者都没有对应的 user 行。
        // prompt 通常是字符串；桌面端带图片打断时是 content 块数组（image… + text），也要还原成用户气泡。
        const kind = (a.origin && a.origin.kind) || '';
        if (kind === 'task-notification') {
          // 任务通知（完成/失败）走附件记成 queued_command：只更新后台任务状态，不显示成用户气泡
          let nt = '';
          if (typeof a.prompt === 'string') nt = a.prompt;
          else if (Array.isArray(a.prompt)) for (const b of a.prompt) if (b && b.type === 'text' && typeof b.text === 'string') nt += b.text;
          bgNotification(nt, tsOfLine(j));
        }
        if (kind === 'peer' || kind === 'remote' || kind === 'cross-session' || kind === 'human') {
          let text = ''; let att = false;
          const atts = [];
          const clean = kind !== 'human' ? stripPeerNotice : stripSystemReminders;
          if (typeof a.prompt === 'string') text = clean(a.prompt);
          else if (Array.isArray(a.prompt)) {
            for (const b of a.prompt) {
              if (!b || typeof b !== 'object') continue;
              if (b.type === 'image' || b.type === 'document') {
                att = true;
                const m = attachmentMetaFromBlock(b);
                if (m && m.id) atts.push(m);
              }
              else if (b.type === 'text' && typeof b.text === 'string') text += clean(b.text);
            }
          }
          text = text.trim();
          if (text || att) { resetDesktopTurnUsage(); out.push({ type: 'user', text, peer: kind !== 'human', msg_id: j.uuid || '', parent_id: j.parentUuid || '', source_id: a.source_uuid || '', att: att || undefined, ...(atts.length ? { attachments: atts } : {}) }); }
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

/** 记下消息身份（uuid / 父节点 / 文本 / 是否带附件），供长按菜单的 Fork / Rewind / Edit 定位。 */
function noteUserEvent(ev) {
  if (ev.type === 'user') {
    // 用户气泡的身份：user 行用行 uuid；queued_command 用附件行 uuid（source_uuid 不在转录里）；
    // 子进程 stdin 消息在 --replay-user-messages 回显里带 uuid。都没有时只能用文本兜底。
    const id = ev.msg_id || ev.source_id || ev.uuid || '';
    if (id) rememberMark(id, ev.parent_id || '', ev.text || '', !!ev.attachments);
  } else if (ev.type === 'tool_use') {
    rememberMark('tu:' + ev.id, '', ev.name || '', false); // 记下工具调用所在位置，用于计算「停在某个工具调用处」的前一条消息
  }
}

/** 把转录文件整段回放进 transcript（旧实现，保留备用：线性回放整棵树）。 */
function loadHistoryFromTranscript(file) {
  resetDesktopTurnUsage();
  let txt;
  try { txt = fs.readFileSync(file, 'utf8'); } catch { return; }
  for (const line of txt.split('\n')) {
    const l = line.trim();
    if (!l) continue;
    let j; try { j = JSON.parse(l); } catch { continue; }
    for (const ev of convertDesktopLine(j)) { if (ev.type === 'plan') continue; noteUserEvent(ev); record(ev); }
  }
}

// =====================================================================
// 历史回放（按祖先链重建）
// =====================================================================
// Claude Code 的转录是「树」而不是线性日志：同一个文件里躺着改写前的旧分支、同一条回复的并行兄弟行
//（同 message.id 的多行 assistant），以及 compact 边界（parentUuid 为空、logicalParentUuid 指向压缩前的末尾）。
// 手机端要看到「从最新一条消息往前的完整对话」，必须从叶子沿 parentUuid ∨ compact 边界的 logicalParentUuid 走出主链，
// 再补上：① 和主链同 message.id 的兄弟 assistant 行（并行工具调用各占一行）② 结果被主链引用的 tool_result 行
//（它们是「链上工具调用的子节点」，但不在叶子链上）。只按文件顺序线性回放会把整棵树的旧分支、重放片段都灌进来。
function lineParent(j) {
  if (!j) return '';
  if (j.parentUuid) return j.parentUuid;
  if (j.type === 'system' && j.subtype === 'compact_boundary' && j.logicalParentUuid) return j.logicalParentUuid;
  return '';
}
function lineNodeId(j) { return (typeof j.uuid === 'string' && j.uuid) || ''; }
/** 从叶子走主链（parentUuid ∨ compact 边界的 logicalParentUuid）。返回 Set(uuid)。 */
function walkAncestors(map, leaf) {
  const chain = new Set();
  let cur = leaf, guard = 0;
  while (cur && map.has(cur) && !chain.has(cur) && guard++ < 200000) {
    chain.add(cur);
    cur = lineParent(map.get(cur).line);
  }
  return chain;
}
/** 主链 + 并行兄弟 assistant 行 + 被引用工具调用的 tool_result 行（含兄弟行的工具调用）；返回 Set(uuid)。 */
function ancestryWithSiblings(lines, map, leaf) {
  const chain = walkAncestors(map, leaf);
  const keep = new Set(chain);
  if (!chain.size) return keep;
  const mids = new Set(); // 主链 assistant 行的 message.id
  for (const u of chain) {
    const j = map.get(u).line;
    if (j.type === 'assistant' && j.message && j.message.id) mids.add(j.message.id);
  }
  // ① 同一 message.id 的并行兄弟行（并行工具调用各占一行）
  for (const j of lines) if (!j.isSidechain && j.type === 'assistant' && j.uuid && j.message && mids.has(j.message.id)) keep.add(j.uuid);
  // ② 这些 assistant 行里的 tool_use（含只在兄弟行里的）对应的 tool_result 行（它们是该 tool_use 的子节点，不在叶子链上）
  const tuIdx = new Map(); // tool_use.id -> 首次出现的行下标
  for (const u of keep) {
    const m = map.get(u); if (!m) continue;
    const j = m.line;
    if (j.type !== 'assistant') continue;
    for (const b of (j.message && j.message.content) || []) if (b && b.type === 'tool_use' && b.id && !tuIdx.has(b.id)) tuIdx.set(b.id, m.idx);
  }
  for (let i = 0; i < lines.length; i++) {
    const j = lines[i];
    if (j.isSidechain || j.type !== 'user' || !j.uuid) continue;
    const c = j.message && j.message.content;
    if (!Array.isArray(c)) continue;
    for (const b of c) if (b && b.type === 'tool_result' && tuIdx.has(b.tool_use_id) && i > tuIdx.get(b.tool_use_id)) { keep.add(j.uuid); break; }
  }
  return keep;
}
/** 历史会话（child 续接 / 桌面 fork 副本）：按祖先链回放完整对话（主链 + 并行兄弟 + 被引用的结果）。 */
function loadHistoryByAncestry(file) {
  resetDesktopTurnUsage();
  const ti = transcriptIndex(file);
  if (!ti) return 0;
  const keep = ancestryWithSiblings(ti.lines, ti.map, ti.leaf);
  let n = 0;
  for (const j of ti.lines) {
    if (!j || j.isSidechain || typeof j.uuid !== 'string' || !j.uuid || !keep.has(j.uuid)) continue;
    const since = tsOfLine(j);
    for (const ev of convertDesktopLine(j)) { if (ev.type === 'plan') continue; if (isDupMirrorUser(ev)) { noteUserEvent(ev); continue; } noteUserEvent(ev); record(ev); trackLiveEvent(ev, since, true); n++; }
  }
  return n;
}

// =====================================================================
// 镜像模式：跟随桌面端正在运行的会话（只读）
// =====================================================================
const recentCompletedNotifs = new Map(); // sid -> timestamp
function emitSessionCompleted(sid, name, project, isError = false) {
  if (!sid) return;
  const dm = desktopMetaFor(sid);
  if (dm && (dm.deleted || dm.archived)) return;
  const now = Date.now();
  const prev = recentCompletedNotifs.get(sid) || 0;
  if (now - prev < 5000) return;
  recentCompletedNotifs.set(sid, now);
  if (recentCompletedNotifs.size > 60) {
    for (const [k, t] of recentCompletedNotifs) if (now - t > 60000) recentCompletedNotifs.delete(k);
  }
  const title = name || (dm && dm.title) || (sid === sessionInfo.session_id ? sessionInfo.name : '') || ('会话 ' + String(sid).slice(0, 8));
  const proj = project || (dm && dm.project) || (sid === sessionInfo.session_id ? baseNameOf(sessionInfo.cwd) : '') || '';
  broadcast({
    type: 'session_completed',
    session_id: sid,
    name: title,
    project: proj,
    is_error: !!isError,
    at: now,
  }, { store: false });
}

function applyDesktopStatus(s) {
  if (!mirror) return;
  let changed = false;
  const state = s.status === 'busy' ? 'busy' : 'ready';
  const prevStatus = mirror.lastStatus;
  if (state !== prevStatus) {
    mirror.lastStatus = state;
    busy = state === 'busy';
    broadcast({ type: 'status', state });
    if (!busy) {
      runningTools.clear(); callStarted.clear(); emitActivity(null);
      if (prevStatus === 'busy') {
        emitSessionCompleted(mirror.sessionId, s.name || sessionInfo.name, baseNameOf(s.cwd || sessionInfo.cwd), false);
      }
    } else if (!activity) {
      // 注册表里的 statusUpdatedAt / promptedAt 只在桌面端状态切换时才刷新（长轮次中途压缩续跑时会停留在旧值），
      // 不可信；这里在刚变为 busy 时从当前时刻起算，随后转录里的 user / api-request 行会把起点校回消息时间。
      turnAnchor = Date.now();
      emitActivity({ kind: 'thinking', label: 'Thinking', since: turnAnchor });
    }
    changed = true;
  }
  if (s.name && s.name !== sessionInfo.name) {
    sessionInfo.name = s.name;
    emitSessionEvent();
    changed = true;
  }
  if (changed) broadcast(sessionsPayload(), { store: false });
}

// ---------- 转录索引：给用户消息长按的 Fork / Rewind / Edit 定位切点 ----------
// { lines, map: Map(uuid -> { line, idx }), leaf, chain: Set(uuid) }；chain = 从最新一条消息沿 parentUuid（∨ compact 边界 logicalParentUuid）走出的当前分支
let tiCache = { file: '', mtime: 0, size: 0, ti: null };
function transcriptIndex(file) {
  let st; try { st = fs.statSync(file); } catch { return null; }
  if (tiCache.file === file && tiCache.mtime === st.mtimeMs && tiCache.size === st.size) return tiCache.ti;
  let txt; try { txt = fs.readFileSync(file, 'utf8'); } catch { return null; }
  const lines = []; const map = new Map();
  let leaf = '';
  for (const raw of txt.split('\n')) {
    const l = raw.trim(); if (!l) continue;
    let j; try { j = JSON.parse(l); } catch { continue; }
    lines.push(j);
    if (typeof j.uuid === 'string' && j.uuid && !map.has(j.uuid)) map.set(j.uuid, { line: j, idx: lines.length - 1 });
    if (!j.isSidechain && typeof j.uuid === 'string' && j.uuid && (j.type === 'user' || j.type === 'assistant')
      && (!j.isMeta || (j.origin && (j.origin.kind === 'peer' || j.origin.kind === 'remote' || j.origin.kind === 'cross-session')))) leaf = j.uuid;
  }
  const chain = walkAncestors(map, leaf);
  const ti = { lines, map, leaf, chain };
  tiCache = { file, mtime: st.mtimeMs, size: st.size, ti };
  return ti;
}

/** 转录行里的「显示用用户文本」：user 行去掉系统注入块；queued_command 取 prompt。 */
function textOfLine(j) {
  if (!j) return '';
  if (j.type === 'user') {
    const c = j.message && j.message.content;
    const orig = (j.origin && j.origin.kind) || '';
    const isPeer = orig === 'peer' || orig === 'remote' || orig === 'cross-session';
    const clean = isPeer ? stripPeerNotice : stripSystemReminders;
    if (typeof c === 'string') return clean(c);
    if (Array.isArray(c)) { let t = ''; for (const b of c) if (b && b.type === 'text') t += clean(b.text || ''); return t.trim(); }
  }
  if (j.type === 'attachment' && j.attachment && j.attachment.type === 'queued_command') {
    const kind = (j.attachment.origin && j.attachment.origin.kind) || '';
    const raw = String(j.attachment.prompt || '');
    return (kind === 'peer' || kind === 'remote' || kind === 'cross-session' ? stripPeerNotice(raw) : stripPhonePrefix(raw)).trim();
  }
  return '';
}

/**
 * 某条用户消息之前的安全切点：沿 parentUuid 向上找最近的、stop_reason=end_turn 的 assistant 行
 *（与桌面端 Rewind 的 forkPoint 一致：保留到上一轮完整回复结束）；找不到就退而求其次用最近的 assistant 行；
 * 都没有 → ''（这条消息之前没有任何助手回复）。
 */
function resolveAnchor(file, msgId) {
  const ti = transcriptIndex(file);
  if (!ti) return { err: '找不到会话转录文件' };
  const m = ti.map.get(msgId);
  if (!m) return { err: '这条消息不在当前转录里（可能还没写入，或来自更早的分支/压缩前的记录），请稍后再试' };
  if (!ti.chain.has(msgId)) return { err: '这条消息已不在当前分支上，不能从这里 Fork / Rewind' };
  let cur = lineParent(m.line);
  let nearest = '';
  const seen = new Set();
  while (cur && ti.map.has(cur) && !seen.has(cur) && seen.size < 200000) {
    seen.add(cur);
    const n = ti.map.get(cur).line;
    if (n.type === 'assistant' && ti.chain.has(cur)) {
      if (!nearest) nearest = cur;
      const sr = n.message && n.message.stop_reason;
      if (sr === 'end_turn') return { anchor: cur, ti };
    }
    cur = lineParent(n);
  }
  return { anchor: nearest, ti };
}

/** 把转录文件里「切点及它的祖先链」按文件顺序回放进 transcript（等同于 CLI --resume-session-at 拷出的前缀）。 */
function loadHistoryAtCut(file, cut) {
  resetDesktopTurnUsage();
  if (!cut) return 0;
  const ti = transcriptIndex(file);
  if (!ti || !ti.map.has(cut)) return 0;
  const keep = ancestryWithSiblings(ti.lines, ti.map, cut);
  const kept = ti.lines.filter((j) => j && !j.isSidechain && typeof j.uuid === 'string' && j.uuid && keep.has(j.uuid));
  let n = 0;
  for (const j of kept) {
    const since = tsOfLine(j);
    for (const ev of convertDesktopLine(j)) { if (ev.type === 'plan') continue; noteUserEvent(ev); record(ev); trackLiveEvent(ev, since, true); n++; }
  }
  return n;
}

function readNewTranscript(silent = false) {
  if (!mirror) return;
  let st; try { st = fs.statSync(mirror.file); } catch { return; }
  let rewritten = false;
  if (st.size < mirror.offset) {
    // 转录被截断/重写（桌面端在运行中的进程里做了 Rewind）：按祖先链重建整段历史（只包括当前分支，不含旧分支），
    // 不把旧内容广播出去；下一次 broadcastAttached 会把重建后的 history 一次性发给客户端。
    log('转录文件变小（', mirror.offset, '→', st.size, '），按桌面端回退重建历史');
    mirror.offset = st.size; mirror.pending = '';
    rewritten = true;
    const rebuilt = rebuildMirrorHistory(mirror);
    if (rebuilt && !silent) {
      broadcastAttached();
      broadcast({ type: 'notice', text: '桌面端已回退到更早的消息，手机已自动同步' });
      broadcast(sessionsPayload(), { store: false });
    }
    return;
  }
  if (st.size === mirror.offset) return;
  const len = st.size - mirror.offset;
  const buf = Buffer.alloc(len);
  let bytesRead = 0;
  const fd = fs.openSync(mirror.file, 'r');
  try { bytesRead = fs.readSync(fd, buf, 0, len, mirror.offset); } finally { fs.closeSync(fd); }
  if (bytesRead <= 0) return;
  mirror.offset += bytesRead;
  if (!mirror.decoder) mirror.decoder = new StringDecoder('utf8');
  mirror.pending += mirror.decoder.write(buf.subarray(0, bytesRead));
  let i;
  while ((i = mirror.pending.indexOf('\n')) >= 0) {
    const line = mirror.pending.slice(0, i).trim();
    mirror.pending = mirror.pending.slice(i + 1);
    if (!line) continue;
    let j; try { j = JSON.parse(line); } catch { continue; }
    applyTranscriptLine(j, silent);
  }
}
/** 防止同一条 peer 消息同时被写成 queued_command 和 user 行（或带附件时预广播过）导致手机端出现双气泡。 */
function isDupMirrorUser(ev) {
  if (!ev || ev.type !== 'user') return false;
  for (let i = transcript.length - 1; i >= 0; i--) {
    const prev = transcript[i];
    if (!prev) continue;
    if (prev.type === 'delta' || prev.type === 'tool_use' || prev.type === 'turn_end') return false;
    if (prev.type === 'user') {
      if (ev.msg_id && prev.source_id && prev.source_id === ev.msg_id) return true;
      if (ev.source_id && prev.msg_id && prev.msg_id === ev.source_id) return true;
      if (ev.text && prev.text === ev.text && (ev.peer || prev.peer || prev.attachments)) return true;
      return false;
    }
  }
  return false;
}
function applyTranscriptLine(j, silent) {
  if (j.type === 'call-started') { onCallStarted(j, silent); return; }
  if (j.type === 'api-request') {
    // 新一次模型请求开始：桌面端等思考真正开始流式输出才从工具标签切到 Thinking（TTFT 中位 ~1.3s），这里延迟切换
    const t = tsOfLine(j);
    if (!turnAnchor) turnAnchor = t;
    if (!runningTools.size) { if (silent) emitActivity({ kind: 'thinking', label: 'Thinking', since: turnAnchor }, true); else scheduleThinking(); }
    return;
  }
  const q = !!silent;
  for (const ev of convertDesktopLine(j)) {
    if (ev.type === 'plan') { if (!silent) broadcast(ev, { store: false }); continue; } // 计划表不进历史（attached.plan 给当前状态）
    if (isDupMirrorUser(ev)) { noteUserEvent(ev); continue; }
    noteUserEvent(ev);
    if (q) record(ev); else broadcast(ev);
    trackLiveEvent(ev, tsOfLine(j), q);
  }
  if (bgChanged && !silent) { bgChanged = false; broadcast(bgEvent(), { store: false }); }
}
/** 从转录文件按祖先链重建 mirror 的 transcript 与活动状态（每次 rebuild 前先清空；只包含当前分支）。 */
function rebuildMirrorHistory(m) {
  resetDesktopTurnUsage();
  const ti = transcriptIndex(m.file);
  if (!ti) return false;
  clearTranscript(); activityClear(true);
  const keep = ancestryWithSiblings(ti.lines, ti.map, ti.leaf);
  for (const j of ti.lines) {
    if (!j) continue;
    if (j.type === 'call-started') { onCallStarted(j, true); continue; }
    if (j.type === 'api-request') { const t = tsOfLine(j); if (!turnAnchor) turnAnchor = t; if (!runningTools.size) emitActivity({ kind: 'thinking', label: 'Thinking', since: turnAnchor }, true); continue; }
    if (j.isSidechain || typeof j.uuid !== 'string' || !j.uuid || !keep.has(j.uuid)) continue;
    const since = tsOfLine(j);
    for (const ev of convertDesktopLine(j)) { if (ev.type === 'plan') continue; if (isDupMirrorUser(ev)) { noteUserEvent(ev); continue; } noteUserEvent(ev); record(ev); trackLiveEvent(ev, since, true); }
  }
  for (const id of [...callStarted.keys()]) if (!runningTools.has(id)) callStarted.delete(id);
  return true;
}

function pollRegistry() {
  if (!mirror) return;
  const root = mirror.root || winRoot();
  const f = root.claude + '/sessions/' + mirror.pid + '.json';
  let s; try { s = JSON.parse(fs.readFileSync(f, 'utf8')); } catch { s = null; }
  if (s && s.sessionId === mirror.sessionId && isAliveIn(root, mirror.pid)) {
    mirror.waiting = 0;
    applyDesktopStatus(s);
    // 桌面端点了 Rewind 但还没发下一条消息时：先提示手机端，等进程切换后再自动同步
    if (mirror.isDesktop && mirror.hostId && Date.now() - (mirror.pendCheck || 0) > 1500) {
      mirror.pendCheck = Date.now();
      const rec0 = desktopStore().byId.get(mirror.hostId);
      const pend = rec0 && rec0.pendingRewindTo ? rec0.pendingRewindTo : '';
      if (pend && pend !== mirror.notedPending) {
        mirror.notedPending = pend;
        broadcast({ type: 'notice', text: '桌面端已选择回退到更早的消息；桌面端发送下一条消息后，手机端会自动同步' }, { store: false });
      } else if (!pend && mirror.notedPending) mirror.notedPending = '';
    }
    return;
  }
  if (!mirror.isDesktop) { stopMirror('桌面端会话已结束'); return; }
  // 桌面端 CLI 进程不在了：可能是桌面端点了 Rewind / Fork / 重启会话，换了新的 cliSessionId（hostSessionId 不变）
  desktopCache.at = 0;
  const fol = findRewindFollow(mirror);
  if (fol) { followRewind(fol); return; }
  const ds = desktopStore();
  const rec = (mirror.hostId && ds.byId.get(mirror.hostId)) || ds.byCli.get(mirror.sessionId) || desktopRecordForCli(mirror.sessionId);
  const pendInfo = pendingRewindOf(rec);
  const pend = rec && rec.pendingRewindTo ? rec.pendingRewindTo : '';
  const moved = !!(rec && rec.cli && rec.cli !== mirror.sessionId &&
    (rec.priorCli.includes(mirror.sessionId) || (rec.rewindEdges || []).some((e) => e.parent === mirror.sessionId)));
  // 新 CLI 已经起来但转录文件还没写出来：findRewindFollow 刚返回 null，再等下一轮
  const leafNow = rec ? (rewindLeafOf(rec) || rec.cli) : '';
  const leafStarting = !!(leafNow && leafNow !== mirror.sessionId && listLiveSessions().some((x) => x.sessionId === leafNow));
  if (pendInfo || moved || pend || leafStarting) {
    if (!mirror.waiting) {
      mirror.waiting = Date.now();
      // 新 CLI 还没起来（桌面端要等用户下一条消息才 spawn）：先按记录里的 forkPoint 把手机端历史裁成回退后的样子
      const edge = ((rec && rec.rewindEdges) || []).find((e) => e.parent === mirror.sessionId) || {};
      const cut = (pendInfo && pendInfo.cut) || (typeof edge.forkPoint === 'string' ? edge.forkPoint : '') || (pend || '');
      const files = [mirror.file, pendInfo && pendInfo.file].filter((x, i, a) => x && a.indexOf(x) === i);
      for (const f of files) {
        const ti = transcriptIndex(f);
        if (cut && ti && ti.map.has(cut)) {
          clearTranscript(); activityClear(true);
          loadHistoryAtCut(f, cut);
          broadcastAttached();
          break;
        }
      }
      broadcast({ type: 'notice', text: '桌面端已回退到更早的消息，手机已同步；等待桌面端继续…' });
      broadcast(sessionsPayload(), { store: false });
    }
    if (Date.now() - mirror.waiting < REWIND_FOLLOW_MS) return;
  }
  stopMirror('桌面端会话已结束');
}

/** 桌面端 Rewind / Fork 后：同一个桌面端会话（hostSessionId）起了新的 CLI 进程（新 cliSessionId），或同一会话换了 pid。 */
function findRewindFollow(m) {
  const lives = listLiveSessions();
  let live = lives.find((x) => x.hostSessionId && m.hostId && x.hostSessionId === m.hostId && x.sessionId !== m.sessionId);
  let sameRestart = false;
  if (!live) {
    const same = lives.find((x) => x.sessionId === m.sessionId && x.pid !== m.pid && (!m.hostId || !x.hostSessionId || x.hostSessionId === m.hostId));
    if (same) { live = same; sameRestart = true; }
  }
  let rec = null;
  if (!live) {
    const ds = desktopStore();
    const r = (m.hostId && ds.byId.get(m.hostId)) || ds.byCli.get(m.sessionId) || desktopRecordForCli(m.sessionId);
    if (r && r.cli && r.cli !== m.sessionId) {
      live = lives.find((x) => x.sessionId === r.cli) || null;
      rec = r;
    }
  }
  if (!live) return null;
  const root = live._root || m.root || winRoot();
  if (!findTranscriptInRoot(root, live.sessionId, live.cwd) && !findTranscript(live.sessionId, live.cwd)) return null; // 转录文件还没写出来，下一轮再试
  if (!rec) {
    const ds = desktopStore();
    rec = (live.hostSessionId && ds.byId.get(live.hostSessionId)) || desktopRecordForCli(live.sessionId) || null;
  }
  return { live, rec, sameRestart };
}

function followRewind(fol) {
  const live = fol.live;
  log('桌面端会话已回退/重启：跟随新 CLI 会话', live.sessionId, '| pid', live.pid);
  if (mirror) { clearInterval(mirror.timer); clearInterval(mirror.regTimer); mirror = null; }
  releaseHookPendings('桌面端会话已回退');
  resetConversation();
  if (!startMirror(live)) {
    broadcast({ type: 'notice', text: '桌面端已回退，但找不到新会话的转录文件' }, { store: false });
    broadcast(sessionsPayload(), { store: false });
    return;
  }
  broadcastAttached();
  broadcast({ type: 'notice', text: fol.sameRestart ? '桌面端会话已重新连接，手机已自动同步' : '桌面端已回退到更早的消息，手机已自动同步' });
  broadcast(sessionsPayload(), { store: false });
}

// =====================================================================
// 等待态：桌面端点了 Rewind / 刚回退，但还没发下一条消息（新 CLI 尚未 spawn，记录里的 cliSessionId 还是旧值）。
// 这时手机端打开这条桌面会话不能拿旧 cli id 去 --resume 起自己的子进程 —— 那样对话会落进桌面端看不到的手机分支。
// 处理：按回退切点回放历史、只读，轮询桌面端会话记录 / 进程注册表；桌面端一发出下一条消息（新 CLI 起来）就自动切到镜像/真同步。
// =====================================================================
const WAIT_HINT = '桌面端刚把这条会话回退到更早的消息、还没继续：手机端现在只读等待，桌面端发出下一条消息后会自动同步；想立刻在手机继续，请点「续接副本 / Fork 副本」或长按消息 Fork / Rewind。';

function clearDesktopWait() {
  if (wait) { clearInterval(wait.timer); wait = null; }
}

function startDesktopWait(rec, pend) {
  const cwd = rec.cwd || rec.originCwd || CWD;
  const root = findRootForCwd(cwd) || (pend.file ? rootOfFile(pend.file) : null) || winRoot();
  const wslEnv = root.kind === 'wsl' ? ('WSL · ' + root.distro) : '';
  detachCurrent(); resetConversation();
  attachMode = 'waiting';
  sessionInfo = {
    session_id: pend.leaf, cwd, model: String(rec.model || '').replace(/\s+/g, '').replace(/\[[^\]]*\]$/, ''), name: rec.title || '',
    permission_mode: rec.permissionMode || PERMISSION_MODE, env: wslEnv, effort: rec.effort || modelsInfo().default_effort, ultracode: !!rec.ultracode,
  };
  clearTranscript(); activityClear(true);
  if (pend.file && pend.cut) loadHistoryAtCut(pend.file, pend.cut);
  else if (pend.file) loadHistoryByAncestry(pend.file);
  wait = { hostId: rec.id, leaf: pend.leaf, parent: pend.parent || rec.cli || '', oldCli: rec.cli || '', cut: pend.cut || '', file: pend.file || '', root, since: Date.now(), timer: null };
  log('桌面端刚回退、尚未继续：进入等待态', '| 记录', String(rec.id).slice(0, 14), '| 旧 cli', String(rec.cli || '').slice(0, 8), '→ 回退末端', pend.leaf.slice(0, 8), '| 切点', String(pend.cut || '').slice(0, 8), '| 历史事件数', transcript.length);
  wait.timer = setInterval(pollDesktopWait, 700);
  broadcastAttached();
  broadcast({ type: 'notice', text: '桌面端刚把这条会话回退到更早的消息，还没继续；手机端先只读等待，等桌面端发出下一条消息后会自动同步（也可以点「Fork 副本」由手机从这个位置继续）' });
  broadcast(sessionsPayload(), { store: false });
}

function finishDesktopWait(live) {
  clearDesktopWait();
  log('等待中的桌面端会话已继续：跟随新 CLI 会话', live.sessionId, '| pid', live.pid);
  resetConversation();
  if (!startMirror(live)) {
    broadcast({ type: 'notice', text: '桌面端会话已继续，但找不到它的转录文件' }, { store: false });
    broadcast(sessionsPayload(), { store: false });
    return;
  }
  broadcastAttached();
  broadcast({ type: 'notice', text: '桌面端已继续这条会话，手机已自动同步' });
  broadcast(sessionsPayload(), { store: false });
}

function stopWaiting(reason) {
  if (attachMode !== 'waiting') return;
  clearDesktopWait();
  attachMode = 'none';
  busy = false;
  activityClear();
  broadcast({ type: 'status', state: 'exited' });
  if (reason) broadcast({ type: 'notice', text: reason });
  broadcast(sessionsPayload(), { store: false });
}

function pollDesktopWait() {
  if (!wait || attachMode !== 'waiting') return;
  const w = wait;
  const lives = listLiveSessions();
  // 1) 桌面端已继续：新 CLI 起来了（回退链末端的 id，或同一桌面会话记录 hostSessionId 下的新 cli 会话；旧进程不算）
  let live = lives.find((x) => x.sessionId === w.leaf) || lives.find((x) => x.hostSessionId && x.hostSessionId === w.hostId && x.sessionId !== w.parent && x.sessionId !== w.oldCli && x.sessionId !== w.leaf) || null;
  if (live) {
    const root = live._root || w.root || winRoot();
    if (findTranscriptInRoot(root, live.sessionId, live.cwd) || findTranscript(live.sessionId, live.cwd)) { finishDesktopWait(live); return; }
    return; // 转录文件还没写出来，下一轮再试
  }
  // 2) 还没继续：看记录是否变了（桌面端又点了一次 Rewind → 切点变了；或桌面端已继续并结束 → 记录推进到新 cli）
  desktopCache.at = 0;
  const rec = desktopStore().byId.get(w.hostId);
  if (!rec) { stopWaiting('桌面端会话记录已不存在，已退出等待'); return; }
  const pend = pendingRewindOf(rec, lives);
  if (!pend) {
    const s = rec.cli || w.leaf;
    const f = s ? findTranscript(s, rec.cwd || rec.originCwd || '') : '';
    clearDesktopWait();
    if (!f) { stopWaiting('桌面端已继续这条会话，但找不到它的转录文件，已退出等待'); return; }
    log('等待中桌面端会话已继续并结束：', s.slice(0, 8), '，按已关闭的桌面会话重新打开');
    attachMode = 'none';
    attachSession(s, false);
    return;
  }
  if (pend.leaf !== w.leaf || (pend.cut || '') !== (w.cut || '')) {
    const oldLeaf = w.leaf, oldCut = w.cut;
    w.leaf = pend.leaf; w.cut = pend.cut || ''; w.parent = pend.parent || w.parent; if (pend.file) w.file = pend.file;
    sessionInfo.session_id = pend.leaf;
    if ((pend.cut || '') !== oldCut) {
      clearTranscript(); activityClear(true);
      if (w.file && pend.cut) loadHistoryAtCut(w.file, pend.cut);
      else if (w.file) loadHistoryByAncestry(w.file);
      log('桌面端在等待期间再次回退：更新切点', String(oldCut || '').slice(0, 8), '→', String(pend.cut || '').slice(0, 8), '| 回退末端', oldLeaf.slice(0, 8), '→', pend.leaf.slice(0, 8));
      broadcastAttached();
      broadcast({ type: 'notice', text: '桌面端又回退了一次，手机已同步到新的回退位置，继续等待桌面端发下一条消息…' }, { store: false });
      broadcast(sessionsPayload(), { store: false });
    }
  }
  if (Date.now() - w.since > REWIND_FOLLOW_MS) stopWaiting('等了很久桌面端都没有继续这条回退后的会话，已退出等待；可在列表里重新打开，或点「Fork 副本」由手机继续');
}

// =====================================================================
// 手机端消息操作：Fork / Rewind / Edit（从某条用户消息派生 child 分支）
// =====================================================================
/** 当前会话作为分支来源：转录文件、工作目录、运行根、模型/模式/强度。 */
function branchSource() {
  if (attachMode === 'child') {
    const sid = sessionInfo.session_id;
    if (!sid) return null;
    const root = childRoot || winRoot();
    // 刚派生、还没发过消息的分支：CLI 要等第一条消息才写出新转录，此时用来源转录定位（前缀与来源的切点链一致），
    // 并且 --resume 仍指向来源会话 id（新分支的转录文件还不存在，不能拿新 id 去 resume）
    let file = findTranscriptInRoot(root, sid, sessionInfo.cwd) || findTranscript(sid, sessionInfo.cwd);
    let resumeSid = sid;
    if (!file && lastChildOpts && lastChildOpts.baseFile && fs.existsSync(lastChildOpts.baseFile)) { file = lastChildOpts.baseFile; resumeSid = lastChildOpts.baseSid || sid; }
    if (!file) return null;
    return {
      mode: 'child', sid, resumeSid, file, root, cwd: sessionInfo.cwd || CWD,
      model: (lastChildOpts && lastChildOpts.model) || sessionInfo.model || '', name: sessionInfo.name || '',
      permissionMode: sessionInfo.permission_mode || PERMISSION_MODE, effort: sessionInfo.effort || '', ultracode: !!sessionInfo.ultracode,
    };
  }
  if (attachMode === 'waiting' && wait && sessionInfo.session_id) {
    // 等待桌面端继续：历史是从父转录（wait.file）的回退切点回放的，Fork / Rewind / Edit 都从这个切点派生手机分支
    if (!wait.file || !fs.existsSync(wait.file)) return null;
    const rec = desktopStore().byId.get(wait.hostId) || {};
    return {
      mode: 'waiting', sid: sessionInfo.session_id, resumeSid: wait.parent || sessionInfo.session_id, file: wait.file, root: wait.root || winRoot(), cwd: sessionInfo.cwd || CWD,
      model: rec.model || sessionInfo.model || '', name: rec.title || sessionInfo.name || '',
      permissionMode: rec.permissionMode || sessionInfo.permission_mode || PERMISSION_MODE,
      effort: rec.effort || sessionInfo.effort || '', ultracode: !!rec.ultracode || !!sessionInfo.ultracode,
    };
  }
  if ((attachMode === 'live' || attachMode === 'mirror') && mirror) {
    const dm = desktopMetaFor(mirror.sessionId) || {};
    return {
      mode: attachMode, sid: mirror.sessionId, resumeSid: mirror.sessionId, file: mirror.file, root: mirror.root || winRoot(), cwd: sessionInfo.cwd || CWD,
      model: dm.model || sessionInfo.model || '', name: sessionInfo.name || dm.title || '',
      permissionMode: sessionInfo.permission_mode || dm.permissionMode || PERMISSION_MODE,
      effort: sessionInfo.effort || dm.effort || '', ultracode: !!sessionInfo.ultracode || !!dm.ultracode,
    };
  }
  return null;
}

/**
 * 从来源会话的切点派生一个由手机控制的 child 进程：
 *   --resume <源 sid> --resume-session-at <切点> --fork-session → CLI 生成新 session id，转录只含切点及之前的内容。
 * 锚点为空（第一条消息之前）时直接开一个同 cwd 的新会话。
 * 手机端始终不动桌面端原会话：在真同步/只读会话上操作 = 在手机端分出一个新分支。
 */
function branchToChild(src, o) {
  const op = o.op, anchor = o.anchor || '';
  const cwd = src.cwd || CWD;
  const root = src.root || winRoot();
  const env = root.kind === 'wsl' ? ('WSL · ' + root.distro) : '';
  let model = String(src.model || '').replace(/\s+/g, '');
  if (model && !model.includes('[')) {
    const hit = modelsInfo().models.find((m) => m.id.replace(/\[[^\]]*\]$/, '') === model);
    if (hit) model = hit.id;
  }
  if (!model) model = NEW_SESSION_MODEL;
  const effort = src.effort || modelsInfo().default_effort;
  const permissionMode = PERMISSION_MODES.includes(src.permissionMode) ? src.permissionMode : PERMISSION_MODE;
  log('消息操作', op, '：从', src.sid, '的切点', anchor || '(开头)', '派生新分支 | cwd', cwd, env ? '| ' + env : '');
  // 手机分支上的 Rewind / Edit 会取代旧分支：旧子进程直接结束（不转入后台）；Fork 不影响原对话，原分支照常转入后台继续跑
  const supersedesOld = op !== 'fork' && src.mode === 'child' && !!src.sid;
  detachCurrent({ keep: !supersedesOld });
  if (supersedesOld && parkedCtxs.has(src.sid)) killParkedCtx(src.sid, '被新分支取代');
  resetConversation();
  attachMode = 'child';
  childRoot = root;
  // 新会话 id 由我们预先分配（--session-id）：CLI 的 -p stream-json 模式在第一条用户消息到来之前
  // 既不发 system/init 也不写转录文件，所以分支的 attached/history 在这里立即广播，而不是等 init。
  const newSid = crypto.randomUUID();
  const rootInfo = root.kind === 'wsl' ? { id: root.id, kind: 'wsl', distro: root.distro, user: root.user } : { id: 'win', kind: 'win' };
  // 父会话 id 取当前列表里代表父会话的那条（桌面端 Rewind 换过 cli id 时指向回退链末端）
  const parentListed = src.mode === 'child' ? src.sid : ((() => { try { return currentCliOf(src.sid) || src.sid; } catch { return src.sid; } })());
  // Fork 的显示名跟桌面端规则一致：根标题 + (fork) / (fork N)，N 取同级（同一父会话下）还没用过的下一个编号；Rewind / Edit 沿用原名
  const forkName = op === 'fork' ? forkNameFor(parentListed, displayedForkName(parentListed ? branchInfoFor(parentListed) : null, src.name || ''), (s) => { try { return currentCliOf(s) || s; } catch { return s; } }) : (src.name || '');
  sessionInfo = {
    session_id: newSid, cwd, model: model.replace(/\[[^\]]*\]$/, ''), name: forkName,
    permission_mode: permissionMode, env, effort, ultracode: !!src.ultracode,
  };
  // 先把切点之前的上下文回放到手机端（与 CLI 即将拷出的新转录一致）
  if (anchor) loadHistoryAtCut(src.file, anchor);
  // Fork 是 Claude 语义的独立对话：新分支单列在会话列表里，旧对话（含旧手机分支）保留不动；
  // Rewind / Edit 是「改写当前对话」，旧分支被新分支取代后才隐藏（仅隐藏手机自己的旧分支，桌面端会话不动）。
  const hideSid = op !== 'fork' && src.mode === 'child' && src.sid && src.sid !== newSid ? src.sid : '';
  if (hideSid) updateOverride(hideSid, { superseded_by: newSid });
  childLaunch = { sid: newSid, cwd, env, root, name: forkName, model, effort, ultracode: !!src.ultracode, at: Date.now() };
  rememberBranch(newSid, {
    kind: op === 'fork' ? 'fork' : op, cwd, env, root: rootInfo, name: forkName, model, effort, ultracode: !!src.ultracode,
    permissionMode, resumeSid: src.resumeSid || src.sid, fork: true, file: src.file, anchor,
    from: op === 'fork' ? parentListed : (src.mode === 'child' || src.mode === 'live' || src.mode === 'mirror' || src.mode === 'waiting' ? src.sid : ''), updated_at: Date.now(),
  });
  rememberBranch(newSid, { updated_at: Date.now() });
  pendingAttach = {
    op, prevSid: src.resumeSid || src.sid, prevMode: src.mode, hideSid, sendText: o.sendText || '', sendUuid: crypto.randomUUID(),
    cutFile: src.file, anchor, startedAt: Date.now(), newSid,
  };
  log('分支新会话 id:', newSid);
  broadcastAttached();
  broadcast(sessionsPayload(), { store: false });
  if (op === 'rewind' && o.prefill) broadcast({ type: 'prefill', text: o.prefill }, { store: false });
  broadcast({ type: 'notice', text: op === 'fork'
    ? '已从这条消息处 Fork 出一个独立的新对话（手机端控制）；原对话不受影响，两个对话都在列表里，可随时切回'
    : op === 'rewind'
      ? '已回退到这条消息之前；原消息已填回输入框，下一条消息将写入这个新分支（原对话不受影响）'
      : '正在从这条消息处修改并发送（写入手机分支；原对话不受影响）…' });
  const sendNow = op === 'edit' && !!o.sendText;
  if (sendNow) busy = true; // 先置位再 spawn，spawnChild 里广播的 status 才是正确的 busy
  spawnChild({ resume: anchor ? (src.resumeSid || src.sid) : undefined, forkAt: anchor || undefined, fork: !!anchor, newSid, cwd, model, permissionMode, effort, root, ultra: !!src.ultracode, baseFile: src.file, baseSid: src.resumeSid || src.sid });
  if (sendNow) {
    turnAnchor = Date.now();
    emitActivity({ kind: 'thinking', label: 'Thinking', since: turnAnchor });
    const content = buildUserContent(root, newSid, o.sendText, []);
    broadcast({ type: 'user', text: o.sendText, msg_id: pendingAttach.sendUuid });
    rememberMark(pendingAttach.sendUuid, '', o.sendText, false);
    const ok = writeCli({ type: 'user', uuid: pendingAttach.sendUuid, message: { role: 'user', content } });
    broadcast({ type: 'status', state: ok ? 'busy' : 'ready' });
    if (!ok) { busy = false; activityClear(); broadcast({ type: 'notice', text: '发送失败：Claude 进程未就绪' }); }
  } else {
    broadcast({ type: 'status', state: 'ready' });
  }
}

/** 分支子进程的 system/init 到达（第一条用户消息发出后才会来）：分支正式生效。历史在派生时已回放，这里不重建。 */
function finishForkInit() {
  const pa = pendingAttach; pendingAttach = null;
  const sid = sessionInfo.session_id;
  log('分支就绪:', pa && pa.op || 'attach', '| 新会话', sid, '| 历史事件数', transcript.length);
  if (childLaunch && childLaunch.sid === sid) childLaunch = null;
  if (sid) rememberBranch(sid, { name: sessionInfo.name || (branchInfoFor(sid) || {}).name || '', model: sessionInfo.model || '', effort: sessionInfo.effort || '', ultracode: !!sessionInfo.ultracode, permissionMode: sessionInfo.permission_mode || '', updated_at: Date.now() });
  emitSessionEvent();
  broadcast({ type: 'status', state: busy ? 'busy' : 'ready' });
  broadcast(sessionsPayload(), { store: false });
  if (sessionInfo.ultracode) sendFlagSettings({ ultracode: true });
}

/** 分支子进程没起来就退出 / 报错：回滚到原会话并说明原因。 */
function failPendingAttach(reason) {
  const pa = pendingAttach; pendingAttach = null;
  const why = String(reason || '未知错误').replace(/\s+/g, ' ').trim().slice(0, 240);
  log('分支启动失败:', why);
  broadcast({ type: 'notice', text: '无法从这条消息处分出分支：' + why + '。已返回原会话' });
  if (pa && pa.newSid) { forgetBranch(pa.newSid); if (pa.op === 'fork') { /* 空 Fork 没起来：不动旧对话 */ } }
  detachCurrent({ keep: false });
  resetConversation();
  if (pa && pa.hideSid) updateOverride(pa.hideSid, { superseded_by: '' });
  if (pa && pa.prevSid) attachSession(pa.prevSid, false);
  else { broadcastAttached(); broadcast(sessionsPayload(), { store: false }); }
}

/** 客户端长按用户消息后的操作：{ type:'message_action', op:'fork'|'rewind'|'edit', message_id, text }。 */
function handleMessageAction(ws, msg) {
  const op = String(msg.op || '');
  if (!['fork', 'rewind', 'edit'].includes(op)) return;
  if (attachMode === 'none' || !sessionInfo.session_id) { sendTo(ws, { type: 'notice', text: '请先打开一个会话' }); return; }
  if (attachMode === 'child' && busy) { sendTo(ws, { type: 'notice', text: '当前分支正在生成回复，请先停止或等这一轮结束后再 Fork / 回退 / 编辑' }); return; }
  if (attachMode === 'child' && !child) { sendTo(ws, { type: 'notice', text: 'Claude 进程未就绪，请稍候再试' }); return; }
  const src = branchSource();
  if (!src) { sendTo(ws, { type: 'notice', text: '找不到当前会话的转录文件，无法定位这条消息' }); return; }
  const msgId = String(msg.message_id || '').trim();
  const clientText = typeof msg.text === 'string' ? msg.text : '';
  if (!UUID_RE.test(msgId)) { sendTo(ws, { type: 'notice', text: '这条消息缺少可定位的 ID（可能是旧缓存），请退回列表重新进入会话后再试' }); return; }
  const res = resolveAnchor(src.file, msgId);
  if (res.err) { sendTo(ws, { type: 'notice', text: res.err }); return; }
  const anchor = res.anchor || '';
  if (!anchor && op === 'rewind') { sendTo(ws, { type: 'notice', text: '这是会话的第一条消息，前面没有可以回退的内容；可以用「编辑并发送」修改后重发，或直接在输入框改' }); return; }
  const lineText = textOfLine(res.ti.map.get(msgId).line);
  const mark = userMarks.get(msgId);
  const origText = lineText || (mark && mark.text) || clientText || '';
  const editText = clientText.trim() || origText.trim();
  if (op === 'edit' && !editText) { sendTo(ws, { type: 'notice', text: '编辑后的内容为空' }); return; }
  branchToChild(src, { op, anchor, prefill: op === 'rewind' ? origText : '', sendText: op === 'edit' ? editText : '' });
}

function stopMirror(reason) {
  if (!mirror) return;
  releaseHookPendings('会话已结束');
  clearInterval(mirror.timer); clearInterval(mirror.regTimer);
  mirror = null;
  attachMode = 'none';
  busy = false;
  killSideChild();
  activityClear();
  bgEndAll('stopped');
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
// 令牌只在 WSL 进程内存里，不出现在命令行；所有辅助脚本放在用户私有目录 ~/.claude-remote/wsl（0700），不落共享 /tmp。
function wslPrivateDir(root) { return root.linuxHome + '/.claude-remote/wsl'; }
function wslLauncherPath(root) { return wslPrivateDir(root) + '/launch.mjs'; }
function wslRelayPath(root) { return wslPrivateDir(root) + '/relay.mjs'; }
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
  try {
    const privDir = path.join(os.homedir(), '.claude-remote', 'wsl');
    fs.mkdirSync(privDir, { recursive: true, mode: 0o700 });
    try { fs.chmodSync(privDir, 0o700); } catch {}
    settingsFile = path.join(privDir, 'settings.json');
    const tmp = settingsFile + '.' + process.pid + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify({ env: Object.assign({}, winEnv, { CLAUDE_CODE_ENTRYPOINT: 'terminal' }) }), { mode: 0o600 });
    try { fs.chmodSync(tmp, 0o600); } catch {}
    fs.renameSync(tmp, settingsFile);
  } catch { settingsFile = ''; }
}
env.CLAUDE_CODE_ENTRYPOINT = 'terminal';
const [bin, ...args] = process.argv.slice(2);
if (!bin) { console.error('missing binary'); process.exit(2); }
const finalArgs = settingsFile ? ['--settings', settingsFile, ...args] : args;
const c = spawn(bin, finalArgs, { stdio: 'inherit', env });
c.on('error', (e) => { console.error('spawn failed:', e.message); process.exit(127); });
c.on('exit', (code, sig) => process.exit(code == null ? (sig ? 1 : 0) : code));
for (const sig of ['SIGTERM', 'SIGINT', 'SIGHUP']) process.on(sig, () => { try { c.kill(sig); } catch {} });
`;
function writeWslPrivateFile(root, linuxPath, content) {
  const dirUnc = root.uncBase + wslPrivateDir(root);
  const targetUnc = root.uncBase + linuxPath;
  try {
    fs.mkdirSync(dirUnc, { recursive: true });
    let cur = null; try { cur = fs.readFileSync(targetUnc, 'utf8'); } catch {}
    if (cur === content) return true;
    const tmpUnc = targetUnc + '.' + process.pid + '.tmp';
    fs.writeFileSync(tmpUnc, content, 'utf8');
    fs.renameSync(tmpUnc, targetUnc);
    try {
      spawnSync('wsl.exe', ['-d', root.distro, '-u', root.user, '--', 'chmod', '700', wslPrivateDir(root)], { timeout: 2500, windowsHide: true });
      spawnSync('wsl.exe', ['-d', root.distro, '-u', root.user, '--', 'chmod', '600', linuxPath], { timeout: 2500, windowsHide: true });
    } catch {}
    return true;
  } catch (e) { log('写入 WSL 私有脚本失败:', e.message); return false; }
}
function ensureWslLauncher(root) { return writeWslPrivateFile(root, wslLauncherPath(root), WSL_LAUNCHER_SRC); }

// ---------- WSL 内的管道中继 ----------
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
function ensureWslRelay(root) { return writeWslPrivateFile(root, wslRelayPath(root), WSL_RELAY_SRC); }
function wslPipeInject(m, frames) {
  return new Promise((resolve) => {
    let settled = false;
    const done = (r) => { if (!settled) { settled = true; resolve(r); } };
    const root = m.root;
    if (!ensureWslRelay(root)) { done({ ok: false, error: '无法在 WSL 中写入中继脚本' }); return; }
    let c;
    try {
      c = spawn('wsl.exe', ['-d', root.distro, '-u', root.user, '--', 'node', wslRelayPath(root)], { stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
    } catch (e) { done({ ok: false, error: e.message }); return; }
    if (c.stdin) c.stdin.on('error', () => {});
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
  // opts.from：给这条消息一个来源名（CLI 会把它记成 origin.from=...）。不指定时 CLI 记成 from=unknown，
  // 模型看到 “reply via SendMessage to the `from=` address” 时只能从会话列表乱挑会话发出去；
  // 指定为不存在的来源名（如 remote-phone）后，即使模型用 SendMessage 也不会落到别的真实会话。
  const from = typeof opts.from === 'string' && opts.from ? opts.from : '';
  if (m.root && m.root.kind === 'wsl') {
    const frame = { type: 'user', message: { role: 'user', content: text } };
    if (from) frame.from = from;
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
        if (from) frame.from = from;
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
const HOOK_URL_RE = /^http:\/\/127\.0\.0\.1:\d+\/hook\/permission\/?(?:\?.*)?$/;
let hookHits = 0; // 收到的 PermissionRequest hook 请求数（/health 里可见，用于确认 hook 是否生效）

/** 该根目录的用户设置里是否已经装了我们的 PermissionRequest hook（只看配置，不代表当前会话是否已加载）。 */
function hookInstalled(root) {
  try {
    const f = ((root && root.claude) || winRoot().claude) + '/settings.json';
    const s = JSON.parse(fs.readFileSync(f, 'utf8'));
    const arr = (s && s.hooks && Array.isArray(s.hooks.PermissionRequest)) ? s.hooks.PermissionRequest : [];
    for (const m of arr) for (const h of ((m && m.hooks) || [])) {
      if (!h || h.type !== 'http' || !HOOK_URL_RE.test(String(h.url || ''))) continue;
      try {
        const u = new URL(String(h.url));
        if (Number(u.port || 80) === PORT || u.searchParams.get('app') === 'claude-remote') return true;
      } catch {}
    }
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

function isLoopbackRemote(req) {
  const remote = req.socket.remoteAddress || '';
  return remote === '127.0.0.1' || remote === '::1' || remote === '::ffff:127.0.0.1';
}
function isLoopbackHostHeader(req) {
  const h = String(req.headers.host || '').trim().toLowerCase();
  if (!h) return true;
  const hostOnly = h.startsWith('[') ? h.slice(0, h.indexOf(']') + 1) : h.split(':')[0];
  return hostOnly === '127.0.0.1' || hostOnly === 'localhost' || hostOnly === '[::1]';
}
function hasForeignOrigin(req) {
  const orig = String(req.headers.origin || '').trim();
  if (!orig) return false;
  try {
    const u = new URL(orig);
    const reqHost = String(req.headers.host || '').trim().toLowerCase();
    return u.host.toLowerCase() !== reqHost && !ALLOWED_ORIGINS.has(u.origin.toLowerCase()) && !ALLOWED_ORIGINS.has(u.host.toLowerCase());
  } catch { return true; }
}
function verifyLocalControlAuth(req, urlObj) {
  if (!isLoopbackRemote(req) || !isLoopbackHostHeader(req)) return false;
  if (req.headers.origin) return false; // 拒绝任何浏览器跨站请求
  if (!HOOK_SECRET) return true;
  const provided = String(req.headers['x-hook-secret'] || (urlObj && urlObj.searchParams.get('s')) || '');
  return !!provided && timingSafeStrEqual(provided, HOOK_SECRET);
}

/** 处理 Claude Code 的 HTTP hook 请求（仅本机回环 + 防 CSRF + 密钥校验）。 */
async function handleHookHttp(req, res, urlObj) {
  if (!verifyLocalControlAuth(req, urlObj)) { sendJson(res, 403, {}); return; }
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
    broadcast(sessionsPayload(), { store: false });
  }, HOOK_WAIT_MS);
  res.on('close', () => { if (!done) { done = true; clearTimeout(timer); pendingPermissions.delete(request_id); broadcast({ type: 'permission_resolved', request_id, allow: false, expired: true, released: true }); broadcast(sessionsPayload(), { store: false }); } });
  pendingPermissions.set(request_id, entry);
  log('hook 审批 → 手机:', tool_name, '| 会话', hookSid.slice(0, 8), '| 桌面模式', body.permission_mode || '');
  broadcast(buildPermissionPayload(request_id, { tool_name, input, description: '', permission_suggestions: suggestions, source: 'hook' }));
  broadcast(sessionsPayload(), { store: false });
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
  if (n) { log('释放 hook 审批', n, '个（' + reason + '）'); broadcast(sessionsPayload(), { store: false }); }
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
  const dm = desktopMetaFor(s.sessionId) || {};
  sessionInfo = { session_id: s.sessionId, cwd: s.cwd, model: null, name: s.name || dm.title || '', permission_mode: dm.permissionMode || '', env: root.kind === 'wsl' ? ('WSL · ' + root.distro) : '', effort: dm.effort || '', ultracode: !!dm.ultracode };
  mirror = { sessionId: s.sessionId, pid: s.pid, file, offset: 0, pending: '', lastStatus: '', timer: null, regTimer: null, socketPath, token, root, lastStopText: '', modeSwitches: new Map(), isDesktop: String(s.entrypoint || '').startsWith('claude-desktop') && (!!s.hostSessionId || !!desktopRecordForCli(s.sessionId)), hostId: s.hostSessionId || '', waiting: 0 };
  log((attachMode === 'live' ? '真同步（管道可写）' : '只读镜像（无管道）') + '会话:', s.name || s.sessionId, '| pid', s.pid, '| 转录', file, '| 管道', socketPath ? '有' : '无', root.kind === 'wsl' ? '| WSL ' + root.distro : '');
  // 先记录重建前文件大小，再按祖先链重建历史，避免窗口期内新写入的行被跳过
  let initSize = 0;
  try { initSize = fs.statSync(file).size; } catch { initSize = 0; }
  rebuildMirrorHistory(mirror);
  mirror.offset = initSize;
  mirror.pending = '';
  mirror.decoder = new StringDecoder('utf8');
  log('历史回放事件数:', transcript.length);
  mirror.timer = setInterval(readNewTranscript, 250);
  mirror.regTimer = setInterval(pollRegistry, 500);
  applyDesktopStatus(s);
  if (s.status === 'busy' || busy) {
    if (!turnAnchor) turnAnchor = Date.now();
    emitActivity(activity || { kind: 'thinking', label: 'Thinking', since: turnAnchor }, true);
  }
  return true;
}

// =====================================================================
// 子进程模式：本服务拉起的 claude CLI（可写：发送、审批、中断、切换模式）
// =====================================================================
function claudeArgs({ resume, fork, forkAt, model, permissionMode, effort, ephemeral, newSid }) {
  const args = [
    '-p',
    '--input-format', 'stream-json',
    '--output-format', 'stream-json',
    '--verbose',
    '--include-partial-messages',
    // 把 stdin 发来的 user 消息带 uuid 回显在 stdout 上（并保留该 uuid 写进转录），Fork / Rewind 才能按消息定位
    '--replay-user-messages',
    '--permission-prompt-tool=stdio',
    '--permission-mode', permissionMode || PERMISSION_MODE,
    // 允许运行中把模式切到 bypassPermissions（CLI 默认拒绝该模式，桌面端自己也带这个参数）
    '--allow-dangerously-skip-permissions',
  ];
  if (effort) {
    const cleanEffort = String(effort).trim().toLowerCase();
    if (['low', 'medium', 'high', 'xhigh', 'max'].includes(cleanEffort)) args.push('--effort', cleanEffort);
  }
  const cleanModel = safeModelArg(model);
  if (cleanModel) args.push('--model', cleanModel);
  if (resume && UUID_RE.test(String(resume))) {
    args.push('--resume', String(resume));
    if (forkAt && UUID_RE.test(String(forkAt))) args.push('--resume-session-at', String(forkAt), '--fork-session');
    else if (fork) args.push('--fork-session');
  }
  // 分支（Fork / Rewind / Edit）由我们预先指定新会话 id：CLI 接受 --session-id 与 --fork-session 并用它写转录
  if (newSid && UUID_RE.test(String(newSid))) args.push('--session-id', String(newSid));
  if (ephemeral) args.push('--no-session-persistence'); // 侧聊 / 临时分析：不写入磁盘、不能续接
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

/** 结束一个子进程及其整棵进程树：Windows 用 taskkill /T /F，POSIX 杀整个进程组并在宽限后升级 SIGKILL。 */
function killProcTree(c) {
  if (!c) return;
  if (IS_WIN && c.pid) {
    try { spawnSync('taskkill', ['/PID', String(c.pid), '/T', '/F'], { windowsHide: true, timeout: 4000 }); } catch {}
    try { c.kill(); } catch {}
    return;
  }
  if (c.pid) {
    const pid = c.pid;
    try { process.kill(-pid, 'SIGTERM'); } catch { try { c.kill('SIGTERM'); } catch {} }
    const t = setTimeout(() => {
      try { process.kill(-pid, 'SIGKILL'); } catch { try { c.kill('SIGKILL'); } catch {} }
    }, 1500);
    if (t.unref) t.unref();
    return;
  }
  try { c.kill(); } catch {}
}

function expirePendingPermissions() {
  for (const id of [...pendingPermissions.keys()]) {
    const p = pendingPermissions.get(id);
    pendingPermissions.delete(id);
    if (p && p.source === 'hook') { try { p.respond(null); } catch {} }
    broadcast({ type: 'permission_resolved', request_id: id, allow: false, expired: true });
  }
}

function killChild() {
  spawnSeq++; // 计数只用于日志/调试；事件归属按 child.__killed 判断
  expirePendingPermissions();
  if (!child) return;
  const c = child;
  child = null;
  childReady = false;
  c.__killed = true; // 让这个进程之后的 stdout / exit 回调全部失效
  try { c.stdin.end(); } catch {}
  killProcTree(c);
}

function writeCli(obj) {
  if (!child || !child.stdin || child.stdin.destroyed || child.stdin.writableEnded || !child.stdin.writable) return false;
  try { child.stdin.write(JSON.stringify(obj) + '\n'); return true; } catch { return false; }
}

/** 发一个控制请求并在 pendingControl 里登记回调；没有子进程时返回 false。 */
function cliControl(request, meta = {}) {
  if (!child) return false;
  const request_id = (meta.prefix || 'ctl') + '-' + crypto.randomUUID();
  pendingControl.set(request_id, { ...meta, subtype: request.subtype });
  return writeCli({ type: 'control_request', request_id, request });
}
function sendFlagSettings(settings) {
  return cliControl({ subtype: 'apply_flag_settings', settings }, { prefix: 'flag', settings });
}

function spawnChild(opts = {}) {
  killChild();
  const cwd = opts.cwd || sessionInfo.cwd || CWD;
  const root = opts.root || childRoot || winRoot();
  lastChildOpts = { ...opts };
  lastChildStderr = '';
  stdoutBuf = '';
  childReady = false;
  childContextWindow = null; childContextUsed = null; lastTurnModel = ''; contextCache = { at: 0, data: null };
  // CLI 在 --input-format stream-json 下要等首条用户消息才会发 system/init，空等阶段不应显示 Starting 或开始计时
  activityClear();
  const args = claudeArgs(opts);
  let c;
  if (root.kind === 'wsl') {
    // 会话在 WSL 里：经 wsl.exe 启动启动器 → 读 WSL settings.json 的 env → 运行 Linux 内的 claude（cwd 用 Linux 路径）
    const bin = wslClaudeBin(root);
    if (!ensureWslLauncher(root)) {
      log('WSL 启动器写入失败，中止启动子进程');
      if (pendingAttach) failPendingAttach('无法写入 WSL 启动器');
      else broadcast({ type: 'notice', text: '无法写入 WSL 启动器，请检查 WSL 目录权限' });
      return;
    }
    log('启动 claude 子进程 [WSL ' + root.distro + ']: cwd =', cwd, '| args =', args.join(' '));
    c = spawn('wsl.exe', ['-d', root.distro, '-u', root.user, '--cd', cwd, '--', 'node', wslLauncherPath(root), bin, ...args], { stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
  } else {
    const launch = resolveClaudeLaunch(CLAUDE_BIN);
    log('启动 claude 子进程: cwd =', cwd, '| bin =', launch.cmd, '| args =', args.join(' '));
    c = spawn(launch.cmd, [...launch.prefix, ...args], { cwd, env: buildChildEnv(), shell: false, detached: !IS_WIN, stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
  }
  if (c.stdin) c.stdin.on('error', (e) => log('claude stdin 写入错误:', e.message));
  child = c;
  c.__killed = false;
  c.__sid = opts.newSid || sessionInfo.session_id || '';
  broadcast({ type: 'status', state: busy ? 'busy' : 'ready' }, { store: false });

  // 事件归属：子进程可能已经切到后台（会话列表里仍在跑）——按它属于哪个会话来处理，
  // 后台期间只写它自己的转录、不推给正在看别的会话的客户端。
  const route = (fn) => {
    if (!c || c.__killed) return;
    if (child === c) { fn(); return; }
    const sid = c.__sid;
    const ctx = sid && parkedCtxs.get(sid);
    if (!ctx || ctx.child !== c) return; // 已被弃管的进程
    inCtx(sid, fn);
  };

  c.stdout.setEncoding('utf8');
  c.stdout.on('data', (chunk) => {
    route(() => {
      stdoutBuf += chunk;
      if (stdoutBuf.length > 32 * 1024 * 1024) {
        log('警告：CLI stdout 单行超过 32MB，已丢弃异常缓冲');
        stdoutBuf = '';
        return;
      }
      let i;
      while ((i = stdoutBuf.indexOf('\n')) >= 0) {
        const line = stdoutBuf.slice(0, i).trim();
        stdoutBuf = stdoutBuf.slice(i + 1);
        if (!line) continue;
        let msg; try { msg = JSON.parse(line); } catch { continue; }
        try { onCliMessage(msg); } catch (e) { log('处理 CLI 消息出错:', e.message); }
      }
    });
  });
  c.stderr.setEncoding('utf8');
  c.stderr.on('data', (d) => {
    route(() => {
      const t = String(d).trim();
      if (t) { lastChildStderr = (lastChildStderr + '\n' + t).slice(-2000); log('[claude stderr]', t.slice(0, 300)); }
    });
  });
  c.on('exit', (code, signal) => {
    if (c.__killed) return; // 已被杀死/替换掉的旧进程
    route(() => {
      log('claude 子进程退出', code, signal || '', muted ? '（后台会话）' : '');
      child = null; childReady = false;
      activityClear();
      for (const id of pendingPermissions.keys()) broadcast({ type: 'permission_resolved', request_id: id, allow: false, expired: true });
      pendingPermissions.clear();
      broadcast(sessionsPayload(), { store: false });
      busy = false;
      bgEndAll('stopped');
      // Fork / Rewind / Edit 分支的 CLI 没起来就退出：回滚到原会话并说明原因
      if (pendingAttach) {
        if (muted) rollbackPendingAttachBg(lastChildStderr || ('Claude 进程退出 (code ' + code + ')'));
        else failPendingAttach(lastChildStderr || ('Claude 进程退出 (code ' + code + ')'));
        return;
      }
      broadcast({ type: 'status', state: 'exited', code });
      broadcast(sessionsPayload(), { store: false });
      if (muted) ctxDeadFlag = true; // 后台进程已退出：收回快照，切回时按转录续接
    });
  });
  c.on('error', (e) => {
    if (c.__killed) return;
    route(() => {
      log('启动 claude 失败:', e.message, muted ? '（后台会话）' : '');
      if (pendingAttach) {
        if (muted) rollbackPendingAttachBg(e.message);
        else failPendingAttach(e.message);
        return;
      }
      broadcast({ type: 'notice', text: '启动 claude 失败: ' + e.message });
    });
  });
}

/** 侧聊（不写入主对话、不带工具副作用的小问题）的常驻子 CLI 参数：在主会话上下文上 fork 一份临时副本，不落盘。 */
function sideArgs() {
  const cwd = sessionInfo.cwd || CWD;
  const root = sessionRootFor(cwd);
  const model = safeModelArg(sessionInfo.model) || safeModelArg(NEW_SESSION_MODEL) || 'claude-fable-5[1m]';
  return { cwd, root, model, args: ['-p', '--input-format', 'stream-json', '--output-format', 'stream-json', '--verbose', '--permission-prompt-tool=stdio', '--permission-mode', 'plan', '--no-session-persistence'] };
}
/** 拉起/复用旁聊常驻子进程：问题走 stdin JSON 的 side_question（不再拼进 argv，Windows shell 也不会截断），
 *  带 history 可连续追问；--fork-session 让它继承主对话上下文但绝不写入主转录。
 *  fresh=true 是旁聊「新对话」：不 resume 主会话，从空白对话开始（不继承主会话上下文，只靠客户端带的 history 连续追问）。 */
function ensureSideChild(fresh = false) {
  if (sideChild) { if (sideChildFresh === !!fresh) return true; killSideChild(); }
  const sid = sessionInfo.session_id;
  if (!sid) return false;
  const { cwd, root, model, args: baseArgs } = sideArgs();
  // 主会话是手机 child 分支时，resume 的应是它「来源」转录（新分支第一轮之后才写自己的转录；没写时用 baseFile）
  let resumeSid = sid;
  if (attachMode === 'child' && lastChildOpts && lastChildOpts.baseFile && !findTranscript(sid, cwd)) { resumeSid = lastChildOpts.baseSid || sid; }
  // 等待桌面端回退后的会话：新 cli 还没有转录，旁聊基于回退切点之前的那份上下文（从父 cli 的切点 fork 出临时副本）
  let waitCut = '';
  let noResume = false;
  if (attachMode === 'waiting' && wait) {
    if (wait.parent && wait.file && wait.cut && findTranscript(wait.parent, cwd)) { resumeSid = wait.parent; waitCut = wait.cut; }
    else noResume = true;
  }
  const safeResumeSid = UUID_RE.test(String(resumeSid || '')) ? String(resumeSid) : '';
  const safeWaitCut = UUID_RE.test(String(waitCut || '')) ? String(waitCut) : '';
  const args = (fresh || noResume || !safeResumeSid) ? [...baseArgs, '--model', model]
    : safeWaitCut ? [...baseArgs, '--model', model, '--resume', safeResumeSid, '--resume-session-at', safeWaitCut, '--fork-session']
    : [...baseArgs, '--model', model, '--resume', safeResumeSid, '--fork-session'];
  const mySeq = ++sideSpawnSeq;
  sideBuf = '';
  let c;
  try {
    if (root.kind === 'wsl') {
      const bin = wslClaudeBin(root);
      if (!ensureWslLauncher(root)) { log('旁聊 WSL 启动器写入失败'); return false; }
      c = spawn('wsl.exe', ['-d', root.distro, '-u', root.user, '--cd', cwd, '--', 'node', wslLauncherPath(root), bin, ...args], { stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
    } else {
      const launch = resolveClaudeLaunch(CLAUDE_BIN);
      c = spawn(launch.cmd, [...launch.prefix, ...args], { cwd, env: buildChildEnv(), shell: false, detached: !IS_WIN, stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
    }
  } catch (e) { log('旁聊子进程启动失败:', e.message); return false; }
  if (c.stdin) c.stdin.on('error', (e) => log('旁聊 stdin 写入错误:', e.message));
  sideChild = c;
  sideChildFresh = !!fresh;
  log(fresh ? '旁聊子进程已启动（常驻 · 新对话，不继承主会话上下文）:' : '旁聊子进程已启动（常驻 · fork 副本不落盘）:', root.kind === 'wsl' ? '[WSL ' + root.distro + '] ' : '', 'cwd', cwd);
  c.stdout.setEncoding('utf8');
  c.stdout.on('data', (chunk) => {
    if (mySeq !== sideSpawnSeq) return;
    sideBuf += chunk;
    if (sideBuf.length > 16 * 1024 * 1024) { sideBuf = ''; return; }
    let i;
    while ((i = sideBuf.indexOf('\n')) >= 0) {
      const line = sideBuf.slice(0, i).trim(); sideBuf = sideBuf.slice(i + 1);
      if (!line) continue;
      let m; try { m = JSON.parse(line); } catch { continue; }
      if (m.type === 'control_response') {
        const id = m.response && m.response.request_id;
        const p = id && sidePending.get(id);
        if (!p) continue;
        sidePending.delete(id);
        if (p.timer) clearTimeout(p.timer);
        const ans = (m.response.subtype === 'success' && m.response.response) ? String(m.response.response.response || '') : '';
        sendTo(p.ws, { type: 'sidechat_reply', request_id: p.clientReq, question: p.question, answer: ans, error: ans ? '' : String(m.response.error || '没有回答').slice(0, 300) });
      } else if (m.type === 'control_request') {
        // 旁聊子进程不该申请权限/执行工具（plan 模式 + 旁聊问答本身不带工具）；真收到就拒绝，免得卡住等审批
        try { c.stdin.write(JSON.stringify({ type: 'control_response', response: { subtype: 'success', request_id: m.request_id, response: { behavior: 'deny', message: '旁聊不执行工具调用' } } }) + '\n'); } catch {}
      } else if (m.type === 'result') {
        // fork 副本只靠 side_question 承载问答；result 只是结束标记，不转发
      }
    }
  });
  c.stderr.setEncoding('utf8');
  c.stderr.on('data', (d) => { if (mySeq !== sideSpawnSeq) return; const t = String(d).trim(); if (t && !/DEP0190|ExperimentalWarning/.test(t)) log('[旁聊 stderr]', t.slice(0, 300)); });
  c.on('exit', () => {
    if (mySeq !== sideSpawnSeq) return;
    sideChild = null;
    failSidePending('旁聊子进程已退出');
  });
  c.on('error', (e) => {
    if (mySeq !== sideSpawnSeq) return;
    log('旁聊子进程出错:', e.message);
    sideChild = null;
    failSidePending('旁聊子进程启动失败：' + e.message);
  });
  return true;
}
function failSidePending(reason) {
  for (const [id, p] of [...sidePending.entries()]) {
    sidePending.delete(id);
    if (p.timer) clearTimeout(p.timer);
    sendTo(p.ws, { type: 'sidechat_reply', request_id: p.clientReq, question: p.question, answer: '', error: reason });
  }
}
function killSideChild() {
  sideSpawnSeq++;
  failSidePending('旁聊已重置');
  if (!sideChild) return;
  const c = sideChild; sideChild = null;
  try { c.stdin.end(); } catch {}
  killProcTree(c);
}
function askSideChild(ws, requestId, question, history, fresh = false) {
  if (sideChild && sideChildFresh !== !!fresh) killSideChild();
  if (!sideChild && !ensureSideChild(fresh)) { sendTo(ws, { type: 'sidechat_reply', request_id: requestId, question, answer: '', error: '旁聊子进程启动失败' }); return true; }
  if (!sideChild) { sendTo(ws, { type: 'sidechat_reply', request_id: requestId, question, answer: '', error: '旁聊子进程不可用' }); return true; }
  const id = 'side-' + crypto.randomUUID();
  const timer = setTimeout(() => {
    const p = sidePending.get(id); if (!p) return;
    sidePending.delete(id);
    sendTo(p.ws, { type: 'sidechat_reply', request_id: p.clientReq, question: p.question, answer: '', error: '侧聊超时（120s）' });
  }, 120000);
  sidePending.set(id, { ws, clientReq: requestId, question, timer });
  try {
    const req = { subtype: 'side_question', question };
    if (history && history.length) req.history = history.map((h) => ({ question: String(h.question || ''), response: String(h.response || '') }));
    sideChild.stdin.write(JSON.stringify({ type: 'control_request', request_id: id, request: req }) + '\n');
  } catch (e) {
    const p = sidePending.get(id); if (p) { sidePending.delete(id); clearTimeout(p.timer); }
    sendTo(ws, { type: 'sidechat_reply', request_id: requestId, question, answer: '', error: '写入旁聊子进程失败：' + e.message });
  }
  return true;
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
    // 后台会话在等审批：带上会话 id，客户端提示用户切过去处理
    ...(muted && sessionInfo.session_id ? { session_id: sessionInfo.session_id, background: true } : {}),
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
      if (m.subtype === 'task_started') {
        // 子进程模式 CLI 直接报任务开始（子代理/后台脚本/工作流）
        const kind = m.task_type === 'local_agent' ? 'agent' : m.task_type === 'local_workflow' ? 'workflow' : m.task_type === 'local_bash' ? 'bash' : 'task';
        const id = m.task_id || m.tool_use_id || '';
        const pend = m.tool_use_id && bgPending.get(m.tool_use_id);
        bgSet(id, { kind: (pend && pend.kind) || kind, title: m.description || (pend && pend.title) || '', detail: (pend && pend.detail) || '', status: 'running', started_at: Date.parse(m.timestamp) || Date.now() });
      } else if (m.subtype === 'task_notification') {
        // 完成/失败/停止通知（摘要形如 'Background command "…" completed (exit code 0)' / 'Agent "…" finished'）
        const summary = String(m.summary || '').replace(/\s+/g, ' ').trim();
        const id = m.task_id || '';
        const title = ((summary.match(/"([^"]+)"/) || [])[1] || '').trim();
        const x = m.status || '';
        const keeps = /^Monitor event:/i.test(summary);
        let st = '';
        if (x === 'failed') st = 'error'; else if (x === 'killed' || x === 'stopped') st = 'stopped'; else if (x === 'completed') st = 'done';
        if (/didn't finish before/i.test(summary) || /was stopped/i.test(summary) || /^Monitor .* stopped/i.test(summary)) st = 'stopped';
        else if (/^Agent ".*" failed/i.test(summary) || /^Background command .* failed/i.test(summary) || /^Dynamic workflow .* failed/i.test(summary)) st = 'error';
        if (!st && !keeps) { if (/completed|finished|stream ended/i.test(summary)) st = 'done'; else if (/failed/i.test(summary)) st = 'error'; else if (/stopped/i.test(summary)) st = 'stopped'; }
        const pend = bgPending.get(id);
        const at = Date.parse(m.timestamp) || Date.now();
        if (id) bgSet(id, { kind: bgKindOfSummary(summary) || (pend && pend.kind), title: title || (pend && pend.title) || undefined, detail: (pend && pend.detail) || undefined, note: (!keeps && summary) ? summary.slice(0, 160) : undefined, status: keeps ? undefined : (st || undefined), ended_at: keeps ? undefined : (st ? at : undefined) });
      } else if (m.subtype === 'background_tasks_changed' && Array.isArray(m.tasks)) {
        // CLI 的权威后台任务列表：{ task_id, task_type, description?, summary?, status? }
        const live = new Set();
        for (const t of m.tasks) {
          if (!t || typeof t.task_id !== 'string' || !t.task_id) continue;
          live.add(t.task_id);
          const kind = t.task_type === 'local_agent' ? 'agent' : t.task_type === 'local_workflow' ? 'workflow' : t.task_type === 'local_bash' ? 'bash' : (t.task_type === 'dream' ? 'monitor' : 'task');
          const desc = String(t.description || '').trim();
          const sum = String(t.summary || '').trim();
          bgSet(t.task_id, {
            kind,
            title: desc || sum || '',
            detail: desc && sum && desc !== sum ? sum : undefined,
            status: t.status === 'completed' ? 'done' : t.status === 'failed' ? 'error' : t.status === 'killed' || t.status === 'stopped' ? 'stopped' : 'running',
          });
        }
        // 之前是 running、但不再出现在列表里的任务 → 视为已结束
        for (const [id, t] of bgTasks) if (t.status === 'running' && !live.has(id)) bgSet(id, { status: 'done' });
      } else if (m.subtype === 'init') {
        childReady = true;
        sessionInfo = {
          session_id: m.session_id || sessionInfo.session_id,
          cwd: m.cwd || sessionInfo.cwd,
          model: m.model || sessionInfo.model,
          name: sessionInfo.name || m.name || '',
          permission_mode: m.permissionMode || sessionInfo.permission_mode || PERMISSION_MODE,
          env: sessionInfo.env || '',
          effort: sessionInfo.effort || '',
          ultracode: !!sessionInfo.ultracode,
          // CLI 支持的斜杠命令（每轮 init 都会带）：/ 自动补全的数据源；terminal_slash_commands 是只能在终端里用的几个
          slash_commands: Array.isArray(m.slash_commands) && m.slash_commands.length ? m.slash_commands.filter((x) => typeof x === 'string') : (sessionInfo.slash_commands || []),
          terminal_slash_commands: Array.isArray(m.terminal_slash_commands) ? m.terminal_slash_commands.filter((x) => typeof x === 'string') : (sessionInfo.terminal_slash_commands || []),
        };
        if (pendingAttach) { finishForkInit(); return; }
        emitSessionEvent();
        broadcast({ type: 'status', state: busy ? 'busy' : 'ready' });
        broadcast(sessionsPayload(), { store: false });
        if (!busy) emitActivity(null);
        else if (activity && activity.label === 'Starting') emitActivity({ kind: 'thinking', label: 'Thinking', since: activity.since });
        // 启动时带过来的思考强度 / Ultracode（--effort 已在命令行里；Ultracode 走 apply_flag_settings）
        if (sessionInfo.ultracode) sendFlagSettings({ ultracode: true });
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
      if (ev.type === 'message_start') {
        // 新一轮请求发出：已用时按本轮起点；等思考/正文真正流式输出再切换标签（子进程在工具跑完后仍显示工具名，与桌面端一致）
        if (!turnAnchor) turnAnchor = Date.now();
        cancelThinkTimer();
      } else if (ev.type === 'content_block_delta' && ev.delta) {
        const t = turnSince(Date.now());
        if (ev.delta.type === 'text_delta' && ev.delta.text) { broadcast({ type: 'delta', kind: 'text', text: ev.delta.text }); if (!runningTools.size && (!activity || activity.kind !== 'text')) { cancelThinkTimer(); emitActivity({ kind: 'text', label: 'Responding', since: t }); } }
        else if (ev.delta.type === 'thinking_delta' && ev.delta.thinking) { broadcast({ type: 'delta', kind: 'thinking', text: ev.delta.thinking }); if (!runningTools.size && (!activity || activity.kind !== 'thinking')) { cancelThinkTimer(); emitActivity({ kind: 'thinking', label: 'Thinking', since: t }); } }
      }
      break;
    }
    case 'assistant': {
      const content = (m.message && m.message.content) || [];
      const now = Date.now();
      const synthetic = m.message && m.message.model === '<synthetic>';
      if (synthetic) {
        // 斜杠命令（/effort /model /compact 等）的回复：CLI 以 <synthetic> 助手消息给出，没有流式 delta，这里直接转成文本显示
        let st = '';
        for (const b of content) if (b && b.type === 'text' && typeof b.text === 'string') st += b.text;
        if (st.trim()) broadcast({ type: 'delta', kind: 'text', text: st });
      }
      for (const block of content) {
        if (block && block.type === 'tool_use') {
          planToolUse(block.name, block.id, block.input);
          bgToolUse(block.name, block.id, block.input);
          broadcast({ type: 'tool_use', id: block.id, name: block.name, summary: summarizeInput(block.name, block.input), input: toolInputText(block.input) });
          const desc = (block.input && typeof block.input === 'object' && typeof block.input.description === 'string') ? block.input.description : '';
          activityToolStart(block.id, block.name, block.input, desc, now);
        }
      }
      if (m.message && typeof m.message.model === 'string' && m.message.model !== '<synthetic>') {
        lastTurnModel = m.message.model;
        if (m.message.model !== sessionInfo.model) { sessionInfo.model = m.message.model; emitSessionEvent(); }
      }
      break;
    }
    case 'user': {
      // --replay-user-messages：stdin 发来的 user 消息会带 uuid 回显。用户气泡已在发送时广播过，这里只记录身份、不重复广播
      const uuid = typeof m.uuid === 'string' ? m.uuid : '';
      const content = (m.message && m.message.content) || [];
      if (Array.isArray(content)) {
        let hasText = false;
        for (const block of content) {
          if (block && block.type === 'text') hasText = true;
          if (block && block.type === 'tool_result') {
            const text = flattenToolResult(block.content);
            broadcast({ type: 'tool_result', tool_use_id: block.tool_use_id, is_error: !!block.is_error, preview: text.slice(0, 500), truncated: text.length > 500, full: text.slice(0, 4000) });
            const pev = planToolResult(block.tool_use_id, text, !!block.is_error);
            if (pev) broadcast(pev, { store: false });
            bgToolResult(block.tool_use_id, text, !!block.is_error);
            if (bgChanged) flushBg();
            activityToolEnd(block.tool_use_id, Date.now());
          }
        }
        if (uuid && hasText && !userMarks.has(uuid)) {
          let t = ''; for (const b of content) if (b && b.type === 'text') t += stripSystemReminders(b.text || '');
          rememberMark(uuid, '', t.trim(), false);
        }
      } else if (typeof content === 'string' && uuid) {
        if (!userMarks.has(uuid)) rememberMark(uuid, '', stripSystemReminders(content), false);
      }
      break;
    }
    case 'control_request': {
      const req = m.request || {};
      if (req.subtype === 'can_use_tool') {
        pendingPermissions.set(m.request_id, { tool_name: req.tool_name, input: req.input || {}, description: req.description || '', suggestions: Array.isArray(req.permission_suggestions) ? req.permission_suggestions : [], source: 'control', sid: sessionInfo.session_id || '' });
        broadcast(buildPermissionPayload(m.request_id, req));
        broadcast(sessionsPayload(), { store: false });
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
        } else if (pending.subtype === 'set_model') {
          if (m.response.subtype === 'success') {
            const mm = (m.response.response && m.response.response.model) || pending.model || '';
            if (mm) sessionInfo.model = mm;
            emitSessionEvent();
            broadcast({ type: 'notice', text: `模型已切换为: ${displayModelName(mm) || mm}` });
          } else {
            const err = m.response.error || (m.response.response && m.response.response.error) || '未知原因';
            log('切换模型失败:', pending.model, err);
            emitSessionEvent();
            broadcast({ type: 'notice', text: `切换模型失败：${typeof err === 'string' ? err : JSON.stringify(err).slice(0, 200)}` });
          }
        } else if (pending.subtype === 'apply_flag_settings') {
          if (pending.settings && pending.settings.effortLevel) sessionInfo.effort = pending.settings.effortLevel;
          if (pending.settings && pending.settings.ultracode !== undefined) sessionInfo.ultracode = !!pending.settings.ultracode;
          emitSessionEvent();
        } else if (pending.subtype === 'get_context_usage') {
          if (m.response.subtype === 'success') broadcast(buildContextUsageFromCli(m.response.response || {}));
          else broadcast({ type: 'context_usage', error: String(m.response.error || '获取上下文用量失败').slice(0, 200) });
        } else if (pending.subtype === 'side_question') {
          const ans = (m.response.subtype === 'success' && m.response.response) ? String(m.response.response.response || '') : '';
          broadcast({ type: 'sidechat_reply', request_id: pending.clientReq || id, question: pending.question || '', answer: ans, error: ans ? '' : String(m.response.error || '没有回答') });
        } else if (pending.subtype === 'interrupt' && m.response.subtype !== 'success') {
          const err = m.response.error || '';
          log('中断请求失败:', err);
          broadcast({ type: 'notice', text: '中断请求失败' + (err ? '：' + err : '') });
        }
      }
      break;
    }
    case 'result': {
      if (pendingAttach && m.is_error) {
        busy = false;
        failPendingAttach(m.result || lastChildStderr || '分支启动失败');
        break;
      }
      busy = false;
      activityClear();
      const lastUsage = m.modelUsage && typeof m.modelUsage === 'object' ? Object.values(m.modelUsage)[0] : null;
      const win = lastUsage && typeof lastUsage.contextWindow === 'number' ? lastUsage.contextWindow : null;
      if (typeof win === 'number' && win > 0) childContextWindow = win;
      const u = m.usage && typeof m.usage === 'object' ? m.usage : null;
      const inTok = u && typeof u.input_tokens === 'number' ? u.input_tokens : null;
      const outTok = u && typeof u.output_tokens === 'number' ? u.output_tokens : null;
      const cacheReadTok = u && typeof u.cache_read_input_tokens === 'number' ? u.cache_read_input_tokens : null;
      const cacheWriteTok = u && typeof u.cache_creation_input_tokens === 'number' ? u.cache_creation_input_tokens : null;
      const used = inTok != null ? (inTok + (cacheReadTok || 0) + (cacheWriteTok || 0)) : null;
      if (used != null) childContextUsed = used;
      broadcast({
        type: 'turn_end',
        is_error: !!m.is_error,
        subtype: m.subtype || '',
        result: typeof m.result === 'string' ? m.result.slice(0, 4000) : '',
        input_tokens: inTok,
        output_tokens: outTok,
        cache_read_tokens: cacheReadTok,
        cache_write_tokens: cacheWriteTok,
        duration_ms: typeof m.duration_ms === 'number' ? m.duration_ms : null,
        num_turns: typeof m.num_turns === 'number' ? m.num_turns : null,
        context_used: used, context_window: win,
      });
      if (!m.is_error) { const pev = endTurnPlan(); if (pev) broadcast(pev, { store: false }); }
      broadcast({ type: 'status', state: 'ready' });
      if (sessionInfo.session_id) {
        emitSessionCompleted(sessionInfo.session_id, sessionInfo.name, baseNameOf(sessionInfo.cwd), !!m.is_error);
      }
      broadcast(sessionsPayload(), { store: false });
      // 手机端新建 / Fork / 回退 / 编辑产生的会话，首轮落盘后自动导入桌面端侧栏
      // （Windows 本机：claude://resume 深链；WSL：直接写桌面端原生 WSL 记录，见 wslDesktopRecordWrite）
      if (attachMode === 'child' && !m.is_error && sessionInfo.session_id) {
        autoImportToDesktop(sessionInfo.session_id);
      }
      break;
    }
    default:
      break; // hook_started / thinking_tokens 等噪声事件不转发
  }
  flushBg();
}

// =====================================================================
// 会话附加 / 切换
// =====================================================================
// CLI 的斜杠命令说明（init 只给命令名，说明由这里补；未知命令只显示名字）
const SLASH_DESC = {
  compact: '压缩对话上下文', clear: '清空对话上下文', context: '查看上下文占用', usage: '查看用量', cost: '查看花费',
  model: '切换模型（如 /model claude-sonnet-5）', effort: '调整思考强度（/effort low|medium|high|xhigh|max）', fast: '切换快速模式',
  config: '打开设置', 'output-style': '切换输出风格', color: '切换颜色主题', focus: '切换专注模式', doctor: '诊断安装环境',
  init: '初始化 CLAUDE.md', mcp: '管理 MCP 服务', agents: '管理子代理', plugins: '管理插件', 'reload-plugins': '重新加载插件',
  'reload-skills': '重新加载技能', rename: '重命名会话', recap: '生成进度回顾', insights: '查看使用洞察', heapdump: '导出堆快照',
  'auto-mode-setup': '配置自动模式', autocompact: '自动压缩上下文', 'security-review': '安全审查', 'deep-research': '深度研究',
  goal: '设定会话目标', exit: '退出当前模式', help: '查看可用命令',
};
const SLASH_FALLBACK = ['compact', 'clear', 'context', 'usage', 'model', 'effort', 'fast', 'config', 'output-style', 'color', 'focus', 'init', 'mcp', 'agents', 'plugins', 'reload-plugins', 'reload-skills', 'rename', 'recap', 'doctor', 'insights'];
function slashCommandsFor(info) {
  const names = Array.isArray(info && info.slash_commands) && info.slash_commands.length ? info.slash_commands : SLASH_FALLBACK;
  const term = Array.isArray(info && info.terminal_slash_commands) ? info.terminal_slash_commands : [];
  const uniq = [...new Set([...names, ...term])];
  return uniq.map((name) => ({ name, desc: SLASH_DESC[name] || '' }));
}
function attachedPayload() {
  const live = attachMode === 'live';
  const waiting = attachMode === 'waiting';
  const dm = desktopMetaFor(sessionInfo.session_id) || {};
  return {
    type: 'attached',
    session_id: sessionInfo.session_id,
    mode: attachMode,
    live,
    waiting,
    readonly: attachMode === 'mirror' || waiting,
    writable: live || attachMode === 'child',
    // 真同步：中断走 cc-msg 管道的 priority:"now"；审批/问答/计划走 PermissionRequest hook（需在用户设置里装好 hook）
    can_interrupt: attachMode === 'child' || (live && !!(mirror && mirror.token)),
    can_set_mode: attachMode === 'child' || (live && !!(mirror && mirror.isDesktop)),
    can_change_model: attachMode === 'child',
    // 真同步/只读会话里原 CLI 进程由桌面端持有：模型、思考强度、Ultracode 都没有下发通道，只能查看
    can_change_effort: attachMode === 'child',
    can_toggle_ultracode: attachMode === 'child',
    can_sidechat: attachMode !== 'waiting' || !!(wait && wait.parent && wait.file && wait.cut && findTranscript(wait.parent, sessionInfo.cwd || '')),
    hook_installed: hookInstalled(mirror && mirror.root),
    cwd: sessionInfo.cwd, model: sessionInfo.model, model_name: displayModelName(sessionInfo.model), name: sessionInfo.name, env: sessionInfo.env || '',
    busy, permission_mode: sessionInfo.permission_mode,
    plan: planEvent(), // 当前计划表（桌面端 pinned task list）；无计划时 active:false
    bg_tasks: bgEvent(), // 当前后台任务表（子代理/工作流/后台脚本/Monitor）；无任务时 active:false
    effort: sessionInfo.effort || '', ultracode: !!sessionInfo.ultracode,
    // / 斜杠命令自动补全：child 会话用 CLI init 带来的真实列表；其余模式给内置常用命令（只有 child 会执行）
    slash_commands: slashCommandsFor(sessionInfo), slash_enabled: attachMode === 'child',
    pinned: !!dm.pinned, archived: !!dm.archived, group_id: dm.group ? dm.group.id : '', group_name: dm.group ? dm.group.name : '',
    project: dm.project || baseNameOf(sessionInfo.cwd), desktop_title: dm.title || '',
    pending: [...pendingPermissions.entries()].map(([request_id, p]) => buildPermissionPayload(request_id, {
      tool_name: p.tool_name, input: p.input, description: p.description, permission_suggestions: p.suggestions, source: p.source,
    })),
  };
}
function activityEvent() {
  if (activity) return { type: 'activity', active: true, kind: activity.kind, label: activity.label, since: activity.since, elapsed_ms: Math.max(0, Date.now() - activity.since) };
  return { type: 'activity', active: false };
}
function broadcastActivity() { broadcast(activityEvent(), { store: false }); }
function historyDelta(sinceSeq) {
  if (!Number.isFinite(sinceSeq) || sinceSeq < 0) return null;
  if (sinceSeq === seq) return { items: [], last_seq: seq };
  if (sinceSeq > seq) return null;
  if (!transcript.length) return null;
  const firstSeq = transcript[0]._startSeq || transcript[0].seq || 0;
  if (sinceSeq + 1 < firstSeq) return null;
  const items = [];
  let bytes = 0;
  for (let i = 0; i < transcript.length; i++) {
    const e = transcript[i];
    if (!e || (e.seq || 0) <= sinceSeq) continue;
    bytes += e._sz || 256;
    if (items.length >= INITIAL_HISTORY_EVENTS || bytes > INITIAL_HISTORY_BYTES) return null;
    items.push(e);
  }
  return { items, last_seq: seq };
}
function sendAttachedTo(ws, resumeReq) {
  const epoch = transcriptEpoch();
  const wantSid = resumeReq && typeof resumeReq.resume_sid === 'string' ? resumeReq.resume_sid : '';
  const wantEpoch = resumeReq && typeof resumeReq.resume_epoch === 'string' ? resumeReq.resume_epoch : '';
  const hasSeq = resumeReq && resumeReq.last_seq != null && resumeReq.last_seq !== '';
  const lastSeq = hasSeq ? Number(resumeReq.last_seq) : NaN;
  const fpNow = transcriptFpCurrent();
  // 内容指纹续传（跨服务端重启 / 跨会话切换仍有效）：手机带上次同步到的历史内容指纹回来。
  const wantFp = resumeReq && typeof resumeReq.resume_fp === 'string' ? resumeReq.resume_fp : '';
  const canFp = !!(wantSid && wantSid === sessionInfo.session_id && wantFp);
  let resume = null;
  if (canFp) {
    if (wantFp === fpNow) resume = { items: [], last_seq: seq, anchor_seq: seq };                       // 内容没变：不用下发历史
    else {
      const at = transcriptFpIndex(wantFp);
      if (at >= 0) {
        const items = transcript.slice(at + 1);
        let bytes = 0, ok = true;
        for (const e of items) { bytes += (e && e._sz) || 256; if (items.length > INITIAL_HISTORY_EVENTS || bytes > INITIAL_HISTORY_BYTES) { ok = false; break; } }
        // anchor_seq：命中的那条事件在当前转录里的 seq；手机缓存里的 seq 可能是旧一次转录的编号，增量按它衔接
        if (ok) resume = { items, last_seq: seq, anchor_seq: (transcript[at] && transcript[at].seq) || 0 };
      }
    }
  }
  if (!resume) {
    const canTryResume = !!(wantSid && wantSid === sessionInfo.session_id && wantEpoch && wantEpoch === epoch && Number.isFinite(lastSeq) && lastSeq >= 0);
    if (canTryResume) resume = historyDelta(lastSeq);
  }
  if (resume) {
    sendTo(ws, { ...attachedPayload(), epoch, last_seq: resume.last_seq, resume: true, has_delta: resume.items.length > 0, fp: fpNow, ...(resume.anchor_seq != null ? { anchor_seq: resume.anchor_seq } : {}) });
    if (resume.items.length > 0) {
      sendTo(ws, { type: 'history_delta', session_id: sessionInfo.session_id, epoch, items: resume.items, last_seq: resume.last_seq, fp: fpNow });
    }
    sendTo(ws, activityEvent());
    return;
  }
  sendTo(ws, { ...attachedPayload(), epoch, last_seq: seq, resume: false, fp: fpNow });
  sendTo(ws, { type: 'history', epoch, last_seq: seq, fp: fpNow, ...historyPage() });
  sendTo(ws, activityEvent());
}
function broadcastAttached() {
  const epoch = transcriptEpoch();
  const fpNow = transcriptFpCurrent();
  broadcast({ ...attachedPayload(), epoch, last_seq: seq, resume: false, fp: fpNow }, { store: false });
  broadcast({ type: 'history', epoch, last_seq: seq, fp: fpNow, ...historyPage() }, { store: false });
  broadcastActivity();
}

function resetConversation() {
  releaseHookPendings('切换会话');
  expirePendingPermissions();
  clearTranscript();
  cancelThinkTimer();
  activity = null; turnAnchor = 0;
  runningTools = new Map(); callStarted = new Map();
  pendingPermissions = new Map();
  pendingControl = new Map();
  pendingAttach = null; // 任何切换都会作废尚未生效的分支派生
  busy = false;
  resetDesktopTurnUsage();
  attachMode = 'none';
  childRoot = null;
  // childContextUsed / childContextWindow / lastTurnModel 只属于上一个子进程的会话；
  // 切到只读镜像/真同步（桌面端持有的进程）后不能再拿旧子进程的用量当本会话的估算值
  childContextUsed = null; childContextWindow = null; lastTurnModel = ''; contextCache = { at: 0, data: null };
  child = null; childReady = false; stdoutBuf = '';
  lastChildOpts = null; lastChildStderr = ''; childLaunch = null;
  turnPlan = null; pendingPlanCalls = new Map();
  bgTasks = new Map(); bgPending = new Map(); bgChanged = false;
  userMarks = new Map();
  clearDesktopWait();
  killSideChild();
}

// ---------- 手机子进程后台继续跑：切到别的会话时不杀进程，把当前会话的状态快照存起来 ----------
// 切回时把快照换回全局，事件继续写它自己的转录；后台期间的输出只记进它的转录（不推给正在看别的会话的客户端），
// 但 sessions / session_completed 照常推送（列表里的运行状态与完成提醒）。
// 只换「按会话的状态」，不换 spawnSeq（全局单调计数）和旁聊子进程（只服务当前在看的会话）。

function grabCtx() { return {
  transcript, seq, transcriptBytes, transcriptGen, attachMode, sessionInfo, busy, pendingPermissions, pendingControl,
  pendingAttach, child, childRoot, childReady, stdoutBuf, childContextWindow, childContextUsed, lastTurnModel, contextCache,
  activity, turnAnchor, runningTools, thinkTimer, callStarted, mirror, wait, userMarks, desktopTurnUsage,
  turnPlan, pendingPlanCalls, bgTasks, bgPending, bgChanged, lastChildOpts, lastChildStderr, childLaunch,
}; }
function applyCtx(c) {
  transcript = c.transcript; seq = c.seq; transcriptBytes = c.transcriptBytes; transcriptGen = c.transcriptGen;
  attachMode = c.attachMode; sessionInfo = c.sessionInfo; busy = c.busy;
  pendingPermissions = c.pendingPermissions; pendingControl = c.pendingControl; pendingAttach = c.pendingAttach;
  child = c.child; childRoot = c.childRoot; childReady = c.childReady; stdoutBuf = c.stdoutBuf;
  childContextWindow = c.childContextWindow; childContextUsed = c.childContextUsed; lastTurnModel = c.lastTurnModel; contextCache = c.contextCache;
  activity = c.activity; turnAnchor = c.turnAnchor; runningTools = c.runningTools; thinkTimer = c.thinkTimer; callStarted = c.callStarted;
  mirror = c.mirror; wait = c.wait; userMarks = c.userMarks; desktopTurnUsage = c.desktopTurnUsage;
  turnPlan = c.turnPlan; pendingPlanCalls = c.pendingPlanCalls; bgTasks = c.bgTasks; bgPending = c.bgPending; bgChanged = c.bgChanged;
  lastChildOpts = c.lastChildOpts; lastChildStderr = c.lastChildStderr; childLaunch = c.childLaunch;
}

/** 当前前台会话如果是活着的 child 子进程，切走时把它（连同全部会话状态）存进后台，而不是杀掉。返回是否已停放。 */
function parkCurrentChild() {
  if (attachMode !== 'child') return false;
  const sid = sessionInfo.session_id;
  if (!sid || !UUID_RE.test(sid)) return false;
  if (parkedCtxs.has(sid)) return true;
  if (!child || child.__killed) return false; // 没有活着的进程：退出事件已清空，无需保留
  const now = Date.now();
  const ctx = grabCtx();
  // thinkTimer 的延时回调读的是全局上下文，不能跟着快照走：停放时清掉它（activity 维持现状，result 时会清）
  if (ctx.thinkTimer) { try { clearTimeout(ctx.thinkTimer); } catch {} ctx.thinkTimer = null; }
  thinkTimer = null;
  ctx.parkedAt = now; ctx.lastAt = now;
  parkedCtxs.set(sid, ctx);
  log('会话转入后台继续运行:', sid.slice(0, 8), busy ? '（正在生成，切走不打断）' : '（空闲，保持进程可随时切回）');
  return true;
}

/** 把后台会话的快照换回全局（调用方已 detach + reset 前台）。 */
function restoreParkedCtx(sid) {
  const ctx = parkedCtxs.get(sid);
  if (!ctx) return false;
  parkedCtxs.delete(sid);
  applyCtx(ctx);
  attachMode = 'child';
  log('切回后台会话:', sid.slice(0, 8), ctx.child && !ctx.child.__killed ? '（进程仍在，直接接着看）' : (ctx.pendingAttach ? '（进程启动中）' : '（进程已退出，发消息时按原会话续接）'));
  return true;
}

/** 在某个后台会话的上下文里同步执行 fn：事件只写它自己的转录，不推给正在看别的会话的客户端。 */
function inCtx(sid, fn) {
  if (!sid) return;
  if (muted) return fn(); // 已在某个后台上下文里（同步嵌套：只会来自同一个进程的事件）
  if (attachMode === 'child' && sessionInfo.session_id === sid) return fn();
  const ctx = parkedCtxs.get(sid);
  if (!ctx) return;
  const fg = grabCtx();
  applyCtx(ctx);
  bgFg = fg; muted = true; ctxDeadFlag = false;
  try { fn(); } finally {
    muted = false;
    const updated = grabCtx();
    updated.lastAt = Date.now();
    if (!updated.busy) updated.idleAt = updated.idleAt || updated.lastAt;
    if (updated.busy) updated.idleAt = 0;
    const fgBack = bgFg; bgFg = null;
    applyCtx(fgBack);
    if (ctxDeadFlag) { ctxDeadFlag = false; if (updated.child) { try { updated.child.__killed = true; killProcTree(updated.child); } catch {} } parkedCtxs.delete(sid); }
    else parkedCtxs.set(sid, updated);
  }
}

/** 在后台上下文处理期间需要读/广播前台状态（会话列表等）时，临时换回前台上下文执行。 */
function withForeground(fn) {
  if (!muted || !bgFg) return fn();
  const parked = grabCtx();
  bgLiveCtx = parked;
  applyCtx(bgFg);
  muted = false;
  try { return fn(); } finally {
    muted = true;
    applyCtx(parked);
    bgLiveCtx = null;
  }
}

/** 某个手机分支的后台状态（正在处理后台事件时以暂存的后台上下文为准，其次是已停放快照）。 */
function parkedView(sid) {
  if (bgLiveCtx && bgLiveCtx.attachMode === 'child' && bgLiveCtx.sessionInfo.session_id === sid) return bgLiveCtx;
  return parkedCtxs.get(sid) || null;
}

/** 后台分支没起来就退出/报错：只回滚它自己的记录，不切前台。 */
function rollbackPendingAttachBg(reason) {
  const pa = pendingAttach; pendingAttach = null;
  const why = String(reason || '未知错误').replace(/\s+/g, ' ').trim().slice(0, 240);
  log('后台分支启动失败:', why);
  if (pa && pa.newSid) forgetBranch(pa.newSid);
  if (pa && pa.hideSid) updateOverride(pa.hideSid, { superseded_by: '' });
  childLaunch = null;
  ctxDeadFlag = true;
  broadcast(sessionsPayload(), { store: false });
}

/** 杀掉并丢弃一个后台会话（删除会话 / 空闲太久 / 服务退出）。 */
function killParkedCtx(sid, why = '') {
  const ctx = parkedCtxs.get(sid);
  if (!ctx) return false;
  parkedCtxs.delete(sid);
  if (ctx.child && !ctx.child.__killed) {
    ctx.child.__killed = true;
    try { ctx.child.stdin.end(); } catch {}
    killProcTree(ctx.child);
  }
  log('结束后台会话进程:', String(sid).slice(0, 8), why ? '（' + why + '）' : '');
  return true;
}

/** 审批请求 id → 登记时所属的会话 id（后台会话的审批在它自己的上下文里登记）。 */
function pendingSidOfRequest(id) {
  for (const [sid, ctx] of parkedCtxs) {
    if (ctx.pendingPermissions && ctx.pendingPermissions.has(id)) return sid;
  }
  return '';
}

function killAllChildren() {
  killChild();
  for (const sid of [...parkedCtxs.keys()]) killParkedCtx(sid, '服务退出');
}

function detachCurrent({ keep = true } = {}) {
  if (keep) { if (!parkCurrentChild()) killChild(); } // 切走：手机子进程转入后台继续跑，不杀；其余照旧杀掉
  else killChild();                                  // 删除当前会话：彻底杀掉，不转入后台
  killSideChild();
  clearDesktopWait();
  if (mirror) {
    clearInterval(mirror.timer); clearInterval(mirror.regTimer);
    mirror = null;
  }
}

// ---------- 手机独立分支（Fork 出的对话）：桌面上看不到，但手机列表里要能看到、随时切回 ----------
// 只登记「当前由手机控制的子进程分支」：新会话 / 续接 / Fork / 回退 / 编辑 都会写一条；同一分支更新 mtime。
// 没发过消息的分支也列出来（CLI 要等第一条消息才写转录）。
const BRANCHES_FILE = path.join(CLAUDE_REMOTE_DIR, 'branches.json');
let branches = null;
function loadBranches() {
  if (branches) return branches;
  try { branches = JSON.parse(fs.readFileSync(BRANCHES_FILE, 'utf8')); } catch { branches = {}; }
  if (!branches || typeof branches !== 'object' || Array.isArray(branches)) branches = {};
  return branches;
}
function saveBranches() {
  try {
    fs.mkdirSync(CLAUDE_REMOTE_DIR, { recursive: true });
    const tmp = BRANCHES_FILE + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(branches, null, 2));
    fs.renameSync(tmp, BRANCHES_FILE);
  } catch (e) { log('保存分支表失败:', e.message); }
}
function rememberBranch(sid, info) {
  if (!sid || !UUID_RE.test(sid)) return;
  const b = loadBranches();
  b[sid] = { ...(b[sid] || {}), ...info, updated_at: Date.now() };
  saveBranches();
}
function branchInfoFor(sid) { return sid ? (loadBranches()[sid] || null) : null; }
/** 删除某个分支记录（手机侧隐藏）；不会动磁盘上的转录。 */
function forgetBranch(sid) { const b = loadBranches(); if (sid && b[sid]) { delete b[sid]; saveBranches(); } }

// 旧版本拉起的手机会话转录入口标记是 sdk-cli（新建/续接）或 claude-desktop-3p + entrypointInherited（从桌面转录 fork 出来继承的），
// 桌面端 CLI 会话列表会过滤隐藏入口的转录，所以这些会话在桌面端看不到。新子进程已统一标成 terminal（见 buildChildEnv / WSL 启动器）；
// 这里把旧手机分支自己的转录也改标成 terminal（只动手机分支、不归桌面端记录所有、当前没有进程在写的转录；幂等）。
const HIDDEN_BRANCH_ENTRY = new Set(['claude-desktop', 'claude-desktop-3p', 'local-agent', 'sdk-cli', 'sdk-ts', 'sdk-py', 'mcp', 'bench', 'remote', 'remote_baku', 'remote_cowork', 'remote_trigger', 'remote_desktop', 'remote_mobile', 'claude_in_slack', 'ssh-remote']);
function restampBranchTranscript(sid, bi, file) {
  try {
    // 保护放在函数里，所有调用点（启动 / attach 续接前）都适用：
    // 归桌面端记录所有的 cli id（桌面端自己列出、原始转录不能动）、手机端删除/已被取代的分支、还有进程在写的转录都不改。
    if (desktopRecordForCli(sid)) return false;
    const ov = overrideOf(sid);
    if (ov.deleted || ov.superseded_by) return false;
    try { if (listLiveSessions().some((s) => s.sessionId === sid)) return false; } catch {}
    const st = fs.statSync(file);
    const text = fs.readFileSync(file, 'utf8');
    let oldFirst = '';
    let changed = 0;
    const out = text.split('\n').map((l) => {
      if (!l.trim()) return l;
      let j; try { j = JSON.parse(l); } catch { return l; }
      if (typeof j.entrypoint !== 'string') return l;
      if (!oldFirst) oldFirst = j.entrypoint + (j.entrypointInherited === true ? '+inherited' : '');
      const hidden = HIDDEN_BRANCH_ENTRY.has(j.entrypoint) || j.entrypoint.startsWith('claude-coworker');
      if (!hidden && j.entrypointInherited === undefined) return l;
      j.entrypoint = 'terminal';
      if (j.entrypointInherited !== undefined) delete j.entrypointInherited;
      changed++;
      return JSON.stringify(j);
    }).join('\n');
    if (!changed) return false;
    fs.writeFileSync(file, out);
    try { fs.utimesSync(file, st.atime, st.mtime); } catch {} // 保留原修改时间，桌面端列表的最近活动时间不乱跳
    log('手机分支转录已改标为 terminal 入口:', sid.slice(0, 8), '原入口', oldFirst, '| 改行数', changed);
    return true;
  } catch (e) { log('改标手机分支转录失败:', sid.slice(0, 8), e.message); return false; }
}
/** 启动时给所有旧手机分支转录改标（归属 / 删除 / 取代 / 运行中都在 restampBranchTranscript 里跳过）。 */
function restampPhoneBranches() {
  for (const [sid, bi] of Object.entries(loadBranches())) {
    if (!bi || !UUID_RE.test(sid)) continue;
    const cwd = bi.cwd || CWD;
    const root = branchRootOf(bi);
    let file = '';
    try { file = findTranscriptInRoot(root, sid, cwd) || findTranscript(sid, cwd); } catch {}
    if (file) restampBranchTranscript(sid, bi, file);
  }
}
/** 刚由本服务拉起、还在启动中的 child（resetConversation 会清掉 childRoot，这里单独存一份供列表显示）。 */
let childLaunch = null; // { sid, cwd, env, root, name, model, effort, ultracode, at }
function findWslRootById(id) { for (const r of wslRoots()) if (r.id === id) return r; return null; }
function branchRootOf(info) {
  try {
    if (info && info.root && info.root.kind === 'wsl') {
      const r = findWslRootById(info.root.id);
      if (r) return r;
      // 根列表暂时没扫到（wsl 未运行 / 缓存过期）：按记录里的 distro/user 重建一个
      if (info.root.distro && info.root.user) {
        const unc = '//wsl.localhost/' + info.root.distro;
        return { id: 'wsl:' + info.root.distro + ':' + info.root.user, kind: 'wsl', distro: info.root.distro, user: info.root.user, uncBase: unc, home: unc + '/home/' + info.root.user, linuxHome: '/home/' + info.root.user, claude: unc + '/home/' + info.root.user + '/.claude' };
      }
    }
  } catch {}
  return winRoot();
}
function branchCwdExists(info) {
  try {
    const root = branchRootOf(info);
    if (root.kind === 'wsl') { try { if (fs.statSync(root.uncBase + info.cwd).isDirectory()) return true; } catch {} return typeof info.cwd === 'string' && info.cwd.startsWith('/'); } // WSL 没运行时 UNC 可能不可达，按路径形态放行
    return fs.statSync(info.cwd).isDirectory();
  } catch { return false; }
}

// ---------- WSL 手机分支 → 桌面端记录 ----------
// 桌面端的 claude://resume 深链 importCliSession 只认 Windows 本机的 ~/.claude/projects（CliSessionDiscovery），
// 生成的记录是普通本机会话、没有 wslConfig，打开时桌面端拿 /home/... 去本机查目录，报「Working directory no longer exists」。
// 原生 WSL 会话记录是桌面端自己连 WSL 时写的（wslConfig:{distro} + sshRemoteProcessId + sshRemoteTranscriptPath 等）。
// 这里按同样形状直接往桌面端会话存储目录写一条 WSL 记录（不复制转录：sshRemoteTranscriptPath 指向 WSL 里的原文件）。
// 桌面端只在启动时读盘、运行中内存里的同名记录会覆盖磁盘，所以和 Fork 父关系一样：每 5 秒巡检补写，退出时再补一次。
const wslRecSeen = new Map(); // 记录文件 → 已处理过的 mtime:size 或 'written'
function buildWslDesktopRecord(sid, bi, root, cwd, file, meta, prev) {
  const now = Date.now();
  const title = bi.name || meta.name || meta.firstPrompt || '';
  const model = bi.model || (meta.model ? meta.model + '[1m]' : '') || '';
  const rec = {
    recordKind: 'ccd',
    sessionId: 'local_' + sid,
    cliSessionId: sid,
    cwd, originCwd: cwd,
    title, titleSource: 'auto',
    model,
    effort: bi.effort || '',
    permissionMode: bi.permissionMode || '',
    wslConfig: { distro: root.distro },
    // 覆盖旧记录时沿用它的 sshRemoteProcessId（有就保留，桌面端看到的是同一条远程进程标识），没有就新生成
    sshRemoteProcessId: (prev && typeof prev.sshRemoteProcessId === 'string' && UUID_RE.test(prev.sshRemoteProcessId)) ? prev.sshRemoteProcessId : crypto.randomUUID(),
    sshRemoteTranscriptPath: (root.linuxHome || ('/home/' + (root.user || ''))) + '/.claude' + String(file).slice(String(root.claude).length).replace(/\\/g, '/'),
    createdAt: bi.createdAt || (bi.updated_at || now),
    lastActivityAt: (meta.mtime || now),
    lastFocusedAt: (bi.updated_at || now),
    indexedAt: now,
    isArchived: false,
    startedFromEnvironmentId: null,
    steeredByRemoteClient: false,
    remoteControlAutoEligible: false,
    remoteMcpServersConfig: [],
    reportFindingsCard: true,
    sessionPermissionUpdates: [],
    alwaysAllowedReasons: [],
    spawnSeed: {},
    priorCliSessionIds: [], givenUpCliSessionIds: [],
  };
  if (meta.lastAssistantUuid) rec.lastAssistantUuid = meta.lastAssistantUuid;
  if (meta.lastUserUuid) rec.latestUserFrameAt = meta.lastUserTs || now;
  return rec;
}
function wslDesktopRecordWrite(sid, bi) {
  if (!IS_WIN || !bi || !UUID_RE.test(sid)) return false;
  try { if (overrideOf(sid).deleted) return false; } catch {}
  const root = branchRootOf(bi);
  if (root.kind !== 'wsl' || !root.distro) return false;
  try { desktopCache.at = 0; } catch {}
  const ds = desktopStore();
  const existing = ds.byCli.get(sid) || null;
  if (existing && existing.distro) return false; // 已是带 wslConfig 的原生 WSL 记录：不动
  const cwd = bi.cwd || '';
  const file = findTranscriptInRoot(root, sid, cwd);
  if (!file) return false;
  let st; try { st = fs.statSync(file); } catch { return false; }
  if (!st.size) return false;
  const dirs = findDesktopStoreDirs();
  if (!dirs.length) return false;
  // 已有同名的「非 WSL」记录（旧版深链导入留下的、或桌面端内存里那份）：直接覆盖成带 wslConfig 的 WSL 记录
  let targetFile = '';
  for (const d of dirs) { const p = path.join(d, 'local_' + sid + '.json'); if (fs.existsSync(p)) { targetFile = p; break; } }
  if (!targetFile) {
    // 新建记录放到记录最多的那个存储目录（主账号/主工作区）
    let best = dirs[0], n = -1;
    for (const d of dirs) { try { const c = fs.readdirSync(d).filter((f) => /^local_.*\.json$/.test(f)).length; if (c > n) { n = c; best = d; } } catch {} }
    targetFile = path.join(best, 'local_' + sid + '.json');
  }
  let cur = {};
  try { cur = JSON.parse(fs.readFileSync(targetFile, 'utf8')) || {}; } catch {}
  // 签名 = 转录 mtime:size + 磁盘记录里是否带 wslConfig：同一版本且磁盘已带 wslConfig 时不重复写；
  // 桌面端内存里的旧记录把磁盘覆盖回无 wslConfig 的样子时签名变了，会重新补写
  const baseKey = Math.round(st.mtimeMs) + ':' + st.size;
  const diskWsl = !!(cur.wslConfig && cur.wslConfig.distro);
  if (wslRecSeen.get(sid) === baseKey + (diskWsl ? 'w' : 'x')) return false;
  let meta; try { meta = extractHistoryMeta(file, st.size); } catch { return false; }
  const rec = { ...cur, ...buildWslDesktopRecord(sid, bi, root, cwd, file, {
    name: meta.name || '', model: meta.model || '', firstPrompt: meta.firstPrompt || '', mtime: Math.round(st.mtimeMs),
    lastAssistantUuid: '', lastUserUuid: '', lastUserTs: 0,
  }, cur) };
  // 保留桌面端在这条旧记录上已经选过的标题/置顶/归档，避免覆盖掉用户设置
  if (!bi.name && cur.title && cur.titleSource !== 'auto') { rec.title = cur.title; rec.titleSource = cur.titleSource || 'user'; }
  if (cur.isStarred !== undefined) rec.isStarred = cur.isStarred;
  if (cur.isArchived !== undefined) rec.isArchived = cur.isArchived;
  delete rec.priorErrorMark; // 旧的 cwd_not_found 失败标记带 wslConfig 后已不适用
  delete rec.error; delete rec.errorCode; delete rec.errorCategory; delete rec.errorAt; delete rec.errorRows;
  try {
    const tmp = targetFile + '.claude-remote.tmp';
    fs.writeFileSync(tmp, JSON.stringify(rec));
    fs.renameSync(tmp, targetFile);
    try { desktopCache.at = 0; } catch {}
    wslRecSeen.set(sid, baseKey + 'w');
    rememberBranch(sid, { desktop_imported: true, desktop_wsl_written: true });
    log('已为 WSL 手机分支写入桌面端 WSL 记录:', sid.slice(0, 8), '| distro', root.distro, '| title', rec.title || '(无)', '| →', path.basename(targetFile));
    return true;
  } catch (e) { log('写入桌面端 WSL 记录失败:', sid.slice(0, 8), e.message); return false; }
}
/** 巡检所有 WSL 手机分支：桌面端还没有 WSL 记录的（或只有旧版无 wslConfig 记录的）就补写。 */
function reconcileWslDesktopRecords() {
  if (!IS_WIN) return 0;
  let n = 0;
  try {
    for (const [sid, bi] of Object.entries(loadBranches())) {
      if (!bi || !UUID_RE.test(sid)) continue;
      // 记录写过之后不因 desktop_wsl_written 而跳过：桌面端内存里的旧记录可能把磁盘覆盖回无 wslConfig 的样子，靠签名判断是否需重写
      const root = bi.root && bi.root.kind === 'wsl' ? bi.root : null;
      if (!root) continue;
      if (wslDesktopRecordWrite(sid, bi)) n++;
    }
  } catch (e) { log('巡检 WSL 桌面端记录失败:', e.message); }
  return n;
}

/** 手机分支转录落盘后，若本机 Claude 桌面端正在运行，自动通过官方 claude://resume?session=<uuid> 深链触发桌面端 importCliSession，直接出现在桌面端侧栏。 */
const desktopImportedSids = new Set();
function isClaudeDesktopRunning(cb) {
  if (IS_WIN) {
    execFile('tasklist.exe', ['/FI', 'IMAGENAME eq Claude.exe', '/NH'], { windowsHide: true, timeout: 3000 }, (err, stdout) => {
      if (err) { cb('unknown'); return; }
      cb(/claude\.exe/i.test(String(stdout || '')) ? 'running' : 'stopped');
    });
    return;
  }
  if (process.platform === 'darwin') {
    execFile('pgrep', ['-x', 'Claude'], { timeout: 3000 }, (err) => {
      if (!err) { cb('running'); return; }
      cb(err.code === 1 ? 'stopped' : 'unknown');
    });
    return;
  }
  if (process.platform === 'linux') {
    execFile('pgrep', ['-fi', 'claude-desktop'], { timeout: 3000 }, (err) => {
      if (!err) { cb('running'); return; }
      cb(err.code === 1 ? 'stopped' : 'unknown');
    });
    return;
  }
  cb('unknown');
}
function autoImportToDesktop(sid, { force = false, silent = true, ws = null } = {}) {
  const notify = (text) => { if (!silent && ws) sendTo(ws, { type: 'notice', text }); };
  if (!sid || !UUID_RE.test(sid)) { notify('无效的会话 ID'); return; }
  if (!IS_WIN && process.platform !== 'darwin') { notify('当前系统不支持自动同步到桌面端'); return; }
  const bi = branchInfoFor(sid);
  if (!force && (desktopImportedSids.has(sid) || (bi && bi.desktop_imported))) return;
  try { desktopCache.at = 0; } catch {}
  // WSL 分支：桌面端深链导入只能生成「本机会话」记录（无 wslConfig，打开时报目录不存在），
  // 改为按桌面端原生 WSL 记录的形状直接写记录（转录留在 WSL 里由桌面端通过 WSL 后端读取）
  const wslRootOfBranch = bi && bi.root && bi.root.kind === 'wsl' ? bi.root : null;
  if (wslRootOfBranch) {
    const rec = desktopRecordForCli(sid);
    if (rec && rec.distro) {
      desktopImportedSids.add(sid);
      if (!bi.desktop_imported) rememberBranch(sid, { desktop_imported: true });
      notify('该会话已在桌面端侧栏中');
      return;
    }
    if (wslDesktopRecordWrite(sid, bi)) {
      desktopImportedSids.add(sid);
      notify('已写入桌面端的 WSL 会话记录：重启桌面端后会在侧栏出现');
      return;
    }
    notify('请先发一条消息让对话落盘，首轮完成后会自动同步到桌面端');
    return;
  }
  if (desktopRecordForCli(sid)) {
    desktopImportedSids.add(sid);
    if (bi && !bi.desktop_imported) rememberBranch(sid, { desktop_imported: true });
    notify('该会话已在桌面端侧栏中');
    return;
  }
  const cwd = (bi && bi.cwd) || sessionInfo.cwd || '';
  const file = findTranscriptInRoot(winRoot(), sid, cwd);
  let size = 0;
  try { size = file ? fs.statSync(file).size : 0; } catch { size = 0; }
  if (!file || size === 0) {
    notify('请先发一条消息让对话落盘，首轮完成后会自动同步到桌面端');
    return;
  }
  isClaudeDesktopRunning((state) => {
    if (state !== 'running') {
      log('跳过自动导入桌面端（未检测到正在运行的 Claude 桌面端）:', sid.slice(0, 8));
      notify('未检测到正在运行的 Claude 桌面端，请先打开桌面端再重试');
      return;
    }
    desktopImportedSids.add(sid);
    if (bi) rememberBranch(sid, { desktop_imported: true });
    const uri = 'claude://resume?session=' + sid;
    try {
      const proc = IS_WIN
        ? spawn('cmd.exe', ['/c', 'start', '', uri], { windowsHide: true, detached: true, stdio: 'ignore' })
        : spawn('open', [uri], { detached: true, stdio: 'ignore' });
      proc.unref();
      log('已自动通知桌面端导入手机会话:', sid.slice(0, 8), '→', uri);
      notify('已通知桌面端导入该会话，请查看桌面端侧栏');
    } catch (e) {
      desktopImportedSids.delete(sid);
      log('触发桌面端导入失败:', sid.slice(0, 8), e.message);
      notify('通知桌面端导入失败：' + e.message);
    }
    // 桌面端收到深链后异步落盘记录：稍后巡检几次，给 fork 记录补上父会话关系
    for (const ms of [1500, 3500, 8000]) {
      const t = setTimeout(() => { try { reconcileDesktopForkLinks(); } catch {} }, ms);
      if (t.unref) t.unref();
    }
  });
}

// ---------- 手机端 Fork 导入桌面端后的父子嵌套 ----------
// 桌面端渲染层按记录里的 forkedFromSessionId（指向父会话记录的 sessionId，形如 local_<uuid>）建父子关系（桌面端 XD/$4）；
// 桌面端自己 Fork 出的记录一直带这个字段，但手机分支走 claude://resume 深链导入（adoptCliSession）生成的记录
// 不带任何父字段、标题也只是自动摘要——所以在桌面端侧栏里成了和父会话并排的两条对话。
// 桌面端只在启动时从磁盘读会话记录，运行中不重读；运行中用内存里的会话存盘时又会把这里的改动覆盖掉。
// 因此：发现手机 fork 分支在桌面端已有记录（且父会话在桌面端也有记录）时，给这条记录补上 forkedFromSessionId
// 和桌面端同款的「父标题 (fork)」标题（去掉 titleSource，与桌面端原生 fork 记录一致）；
// 每 5 秒巡检（被桌面端改写就补回），桌面端退出收尾时再补一次。桌面端下次启动重读记录后即嵌到父会话下。
const forkLinkSeen = new Map(); // 记录文件 → 已检查过（无需再读）的 mtime:size
function desktopForkTitleFor(childId, parentRec) {
  const parentTitle = String((parentRec && parentRec.title) || '').trim();
  if (!parentTitle) return '';
  let title = forkTitleFor(parentTitle);
  const used = new Set();
  try {
    for (const r of desktopStore().records) {
      if (!r || r.id === childId) continue;
      if (r.forkedFrom === parentRec.id) used.add(String(r.title || ''));
    }
  } catch {}
  for (let i = 0; i < 50 && used.has(title); i++) title = forkTitleFor(title);
  return title;
}
function reconcileDesktopForkLinks() {
  if (!IS_WIN) return 0;
  let patched = 0;
  try {
    const dirs = findDesktopStoreDirs();
    if (!dirs.length) return 0;
    for (const [sid, bi] of Object.entries(loadBranches())) {
      if (!bi || bi.kind !== 'fork' || !UUID_RE.test(sid)) continue;
      try { if (overrideOf(sid).deleted) continue; } catch {}
      const parentSid = bi.from || bi.resumeSid || '';
      if (!parentSid || parentSid === sid) continue;
      // 桌面端导入手机会话时记录固定落成 local_<cli id>.json
      let childFile = '';
      const childName = 'local_' + sid + '.json';
      for (const dir of dirs) { const p = path.join(dir, childName); if (fs.existsSync(p)) { childFile = p; break; } }
      if (!childFile) continue; // 桌面端还没导入这条分支
      let st; try { st = fs.statSync(childFile); } catch { continue; }
      const seenKey = st.mtimeMs + ':' + st.size;
      if (forkLinkSeen.get(childFile) === seenKey) continue;
      let j; try { j = JSON.parse(fs.readFileSync(childFile, 'utf8')); } catch { continue; }
      if (!j || j.sessionId !== 'local_' + sid) continue;
      // 桌面端原生 fork（spawnedFrom / lineage）、手动嵌套（displayParentSessionId）或已分离的记录不动；已有 forkedFromSessionId 的视为已处理
      if (j.forkedFromSessionId || j.displayParentSessionId || j.lineageDetached || j.lineage || j.spawnedFrom) { forkLinkSeen.set(childFile, seenKey); continue; }
      let parentRec = null;
      try { parentRec = desktopRecordForCli(parentSid); } catch {}
      if (!parentRec || parentRec.id === j.sessionId) continue; // 父会话在桌面端还没有记录：下一轮再试
      const title = desktopForkTitleFor(j.sessionId, parentRec);
      const out = { ...j, forkedFromSessionId: parentRec.id };
      if (bi.anchor && UUID_RE.test(String(bi.anchor))) out.forkedAtMessageUuid = String(bi.anchor);
      if (title && (out.title !== title || 'titleSource' in out)) { out.title = title; delete out.titleSource; out.titleSetAtMs = Date.now(); }
      // 写回前确认桌面端没有在这期间改过这个文件
      let st2; try { st2 = fs.statSync(childFile); } catch { continue; }
      if (st2.mtimeMs !== st.mtimeMs || st2.size !== st.size) continue;
      try {
        const tmp = childFile + '.claude-remote.tmp';
        fs.writeFileSync(tmp, JSON.stringify(out));
        fs.renameSync(tmp, childFile);
        patched++;
        let st3; try { st3 = fs.statSync(childFile); forkLinkSeen.set(childFile, st3.mtimeMs + ':' + st3.size); } catch {}
        // 同步内存缓存，避免同一轮里给兄弟 fork 起名时拿到旧标题
        const cached = desktopCache.byId.get(out.sessionId);
        if (cached) { cached.forkedFrom = parentRec.id; if (title) { cached.title = title; cached.titleSource = ''; } }
        log('已给桌面端导入的 Fork 记录补上父会话关系:', sid.slice(0, 8), '→', parentRec.id.slice(0, 14), '| 标题', out.title, '（桌面端下次启动后嵌到父会话下）');
      } catch (e) { log('补写桌面端 Fork 记录失败:', sid.slice(0, 8), e.message); }
    }
  } catch (e) { log('巡检桌面端 Fork 父关系失败:', e.message); }
  return patched;
}

/** 附会话 / 新建会话被拒绝：通知客户端收起加载遮罩并展示原因（否则遮罩会一直停在“正在加载对话…”）。 */
function failAttach(text) {
  broadcast({ type: 'attach_failed' }, { store: false });
  broadcast({ type: 'notice', text }, { store: false });
}

/** 手机端打开某个会话。live 桌面会话 → 只读镜像；fork=true → 派生副本由手机控制；历史会话 → 直接续接。 */
function attachSession(sid, fork, opts = {}, ws = null, resumeReq = null) {
  if (!sid || !UUID_RE.test(String(sid))) { failAttach('会话 ID 无效，无法打开'); return; }
  // 桌面端 Rewind / Fork 之后旧 cli id 会被换掉（记在记录的 priorCliSessionIds / rewindEdges 里）：
  // 点的是旧 id 时自动跳到该桌面会话现在正在用的 cli 会话
  try {
    desktopCache.at = 0;
    const cur = currentCliOf(sid);
    if (cur && cur !== sid) { log('旧会话 id 已被桌面端回退链取代，改附:', String(sid).slice(0, 8), '→', String(cur).slice(0, 8)); sid = cur; }
  } catch {}
  const ov0 = overrideOf(sid);
  if (ov0 && ov0.superseded_by) { log('该分支已被新分支取代，改附:', String(sid).slice(0, 8), '→', String(ov0.superseded_by).slice(0, 8)); sid = String(ov0.superseded_by); }
  if (attachMode !== 'none' && sessionInfo.session_id === sid && !fork && attachMode !== 'pending') {
    if (ws) sendAttachedTo(ws, resumeReq); else broadcastAttached();
    return;
  }

  const liveNow = listLiveSessions();
  const live = liveNow.find((s) => s.sessionId === sid) || null;
  // 桌面端自己开的会话：entrypoint 是桌面端且带 hostSessionId（或该 id 归桌面端记录所有）；本服务自己拉起的 -p 子进程不算
  const desktopLive = !!(live && String(live.entrypoint || '').startsWith('claude-desktop') && (live.hostSessionId || desktopRecordForCli(sid)));
  // 桌面端记录正在「已 Rewind、还没发下一条消息」的等待窗口里：不能当成普通已关闭会话去 --resume 起手机子进程
  // （那样新消息会写进手机自己的分支转录，桌面端看不到）。桌面端正开着这条 cli 会话时也不走手机分支。
  const recOwn = desktopRecordForCli(sid);
  const pendNow = !desktopLive ? pendingRewindOf(recOwn, liveNow) : null;
  if (pendNow && recOwn) {
    const dmp = desktopMetaFor(sid);
    if (dmp && dmp.deleted) { failAttach('该会话已被删除'); return; }
    if (fork) {
      // 等待窗口里点「Fork 副本 / 在手机续接（副本）」：从桌面端回退后的位置（切点）派生一个由手机控制的副本
      const cwd = recOwn.cwd || recOwn.originCwd || CWD;
      const root = findRootForCwd(cwd) || (pendNow.file ? rootOfFile(pendNow.file) : null) || winRoot();
      if (!pendNow.file || !fs.existsSync(pendNow.file)) { failAttach('找不到这条会话的回退切点转录，暂时无法派生副本'); return; }
      if (!cwdExistsIn(root, cwd)) { failAttach('会话目录不存在，无法打开: ' + cwd); return; }
      branchToChild({
        mode: 'waiting', sid: pendNow.leaf, resumeSid: pendNow.parent || recOwn.cli || pendNow.leaf, file: pendNow.file, root, cwd,
        model: opts.model || recOwn.model || '', name: recOwn.title || '', permissionMode: recOwn.permissionMode || PERMISSION_MODE,
        effort: opts.effort || recOwn.effort || '', ultracode: typeof opts.ultracode === 'boolean' ? opts.ultracode : !!recOwn.ultracode,
      }, { op: 'fork', anchor: pendNow.cut || '' });
      return;
    }
    startDesktopWait(recOwn, pendNow);
    return;
  }

  // 手机独立分支（Fork / 新建 / 续接 / 回退 / 编辑 产生）：由手机自己的 child 进程接管，
  // 不用桌面端记录/历史目录的元信息（新建或没发过消息的分支还可能没有转录文件）。
  const bi = !fork && !desktopLive ? branchInfoFor(sid) : null;
  if (bi) {
    // 切回在后台继续跑的分支：把它的上下文快照换回前台，不再重新拉起
    const pk = parkedCtxs.get(sid);
    if (pk) {
      if (pk.child && !pk.child.__killed) {
        detachCurrent(); resetConversation();
        restoreParkedCtx(sid);
        if (ws) sendAttachedTo(ws, resumeReq); else broadcastAttached();
        broadcast({ type: 'status', state: busy ? 'busy' : 'ready' }, { store: false });
        broadcast(sessionsPayload(), { store: false });
        return;
      }
      // 进程已退出（空闲太久被回收 / 启动失败）：丢掉快照，按下面的普通路径续接
      parkedCtxs.delete(sid);
    }
    // 当前正在跑的就是这条分支（有 child 进程 / 正在启动）：不重拉进程，直接回复 attached/history（支持增量续接）
    if (attachMode === 'child' && sessionInfo.session_id === sid && (child || pendingAttach || (childLaunch && childLaunch.sid === sid))) {
      if (ws) sendAttachedTo(ws, resumeReq); else broadcastAttached();
      return;
    }
    const root = branchRootOf(bi);
    const cwd = bi.cwd || CWD;
    const ownFile = findTranscriptInRoot(root, sid, cwd) || findTranscript(sid, cwd);
    const srcFile = bi.file && fs.existsSync(bi.file) ? bi.file : '';
    if (!ownFile && !srcFile && bi.kind !== 'new') { failAttach('这个手机分支的来源转录已不存在，无法恢复'); return; }
    detachCurrent(); resetConversation();
    attachMode = 'child';
    childRoot = root;
    // 分支自己的会话 id 始终不变：有它自己的转录就按原 id 续接；还没写过转录就按原 id 从来源切点 fork（新消息落盘时写回同一个 id）
    sessionInfo = {
      session_id: sid, cwd, model: String(bi.model || NEW_SESSION_MODEL).replace(/\[[^\]]*\]$/, ''), name: bi.name || '',
      permission_mode: bi.permissionMode || PERMISSION_MODE, env: bi.env || (root.kind === 'wsl' ? 'WSL · ' + root.distro : ''),
      effort: bi.effort || modelsInfo().default_effort, ultracode: !!bi.ultracode,
    };
    clearTranscript(); activityClear(true);
    // 回放：有自己的转录 → 按祖先链回放它；没有 → 回放来源切点之前的上下文（未发过消息的新分支为空）
    if (ownFile) loadHistoryByAncestry(ownFile);
    else if (bi.anchor && srcFile) loadHistoryAtCut(srcFile, bi.anchor);
    childLaunch = { sid, cwd, env: sessionInfo.env, root, name: bi.name || '', model: bi.model || NEW_SESSION_MODEL, effort: sessionInfo.effort, ultracode: !!sessionInfo.ultracode, at: Date.now() };
    pendingAttach = { op: 'attach', prevSid: bi.resumeSid || sid, prevMode: 'child', hideSid: '', sendText: '', sendUuid: '', cutFile: ownFile || srcFile, anchor: bi.anchor || '', startedAt: Date.now(), newSid: sid };
    if (ws) sendAttachedTo(ws, resumeReq); else broadcastAttached();
    if (ownFile) restampBranchTranscript(sid, bi, ownFile); // 旧版本拉起的转录还是隐藏入口标记：续接前先改标，桌面端 30 秒内刷新时就能列出来
    if (ownFile) {
      spawnChild({ resume: sid, cwd, model: bi.model || NEW_SESSION_MODEL, permissionMode: sessionInfo.permission_mode, effort: sessionInfo.effort, root, ultra: !!sessionInfo.ultracode, baseFile: ownFile, baseSid: sid });
    } else if (bi.kind === 'new' || !bi.resumeSid) {
      spawnChild({ cwd, model: bi.model || NEW_SESSION_MODEL, permissionMode: sessionInfo.permission_mode, effort: sessionInfo.effort, root, ultra: !!sessionInfo.ultracode, newSid: sid });
    } else {
      spawnChild({ resume: bi.resumeSid, forkAt: bi.anchor || undefined, fork: true, newSid: sid, cwd, model: bi.model || NEW_SESSION_MODEL, permissionMode: sessionInfo.permission_mode, effort: sessionInfo.effort, root, ultra: !!sessionInfo.ultracode, baseFile: srcFile, baseSid: bi.resumeSid });
    }
    broadcast(sessionsPayload(), { store: false });
    return;
  }

  const dm = desktopMetaFor(sid);
  if (dm && dm.deleted) { failAttach('该会话已被删除'); return; }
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
    if (!startMirror(live)) { failAttach('找不到该会话的转录文件'); broadcast(sessionsPayload(), { store: false }); return; }
    log('客户端打开会话（只读镜像）:', live.name || sid);
    if (ws) sendAttachedTo(ws, resumeReq); else broadcastAttached();
    return;
  }

  // 需要拉起自己的 CLI 子进程：历史会话直接续接；运行中的桌面会话 fork 成副本（不动桌面端）
  const cwd = meta.cwd || CWD;
  // 会话属于哪个根：先看运行中的进程，再看 cwd 是不是 WSL 里的 Linux 路径，最后看转录文件在哪
  const root = (live && live._root) || findRootForCwd(cwd) || (histFile && rootOfFile(histFile)) || winRoot();
  if (!cwdExistsIn(root, cwd)) { failAttach('会话目录不存在，无法打开: ' + cwd); return; }
  // 同一会话在别的根（如本机 ssh 存根）也有转录时，回放改用所选根里的那份
  if (!histFile || !histFile.startsWith(root.claude)) {
    const p = findTranscriptInRoot(root, sid, cwd);
    if (p) histFile = p;
  }

  // 模型选择：桌面端会话的 --model 形如 "claude-fable-5[1m]"，转录里记录的是去掉后缀的 "claude-fable-5"。
  // 续接旧会话时优先沿用其模型；拿不准就用桌面端默认模型。
  const dModel = dm && dm.model ? String(dm.model) : '';
  const metaModel = meta.model ? String(meta.model).replace(/\[[^\]]*\]$/, '') : '';
  const resumeModel = opts.model || (MODEL || (dModel || (metaModel ? metaModel + '[1m]' : NEW_SESSION_MODEL)));
  const resumeEffort = opts.effort || (dm && dm.effort) || modelsInfo().default_effort;
  const resumeUltra = typeof opts.ultracode === 'boolean' ? opts.ultracode : !!(dm && dm.ultracode);
  const wslEnv = root.kind === 'wsl' ? ('WSL · ' + root.distro) : '';
  detachCurrent(); resetConversation();
  attachMode = 'child';
  childRoot = root;
  // 派生副本预先分配新会话 id（--session-id）：第一条消息发出前 CLI 不写转录，attached 仍能立即显示正确的副本 id
  const childSid = fork ? crypto.randomUUID() : sid;
  sessionInfo = {
    session_id: childSid, cwd, model: resumeModel.replace(/\[[^\]]*\]$/, ''), name: (dm && dm.title) || meta.name || '',
    permission_mode: (dm && dm.permissionMode) || PERMISSION_MODE, env: wslEnv,
    effort: resumeEffort, ultracode: resumeUltra,
  };
  clearTranscript(); activityClear(true);
  if (histFile && fs.existsSync(histFile)) loadHistoryByAncestry(histFile); // 先回放旧内容（按祖先链，完整对话）
  log('客户端打开会话（' + (fork ? '派生副本' : '续接') + '）:', meta.name || sid, '| cwd', cwd, '| model', resumeModel, '| effort', resumeEffort, resumeUltra ? '| ultracode' : '', wslEnv ? '| ' + wslEnv : '');
  // Fork 的显示名按桌面端规则：父会话标题 + (fork) / (fork N)；父会话被桌面端 Rewind 换过 cli id 时，以当前列出的那条为准
  const parentNow = currentCliOf(sid) || sid;
  const parentMeta = desktopMetaFor(parentNow);
  const parentTitle = (parentMeta && parentMeta.title) || (histFile ? (extractHistoryMeta(histFile, (() => { try { return fs.statSync(histFile).size; } catch { return 0; } })()).name || '') : '') || '';
  const forkName = fork ? forkNameFor(parentNow, displayedForkName(branchInfoFor(parentNow), parentTitle || sessionInfo.name || ''), (s) => { try { return currentCliOf(s) || s; } catch { return s; } }) : sessionInfo.name;
  if (fork) { sessionInfo.name = forkName; }
  childLaunch = { sid: childSid, cwd, env: wslEnv, root, name: sessionInfo.name, model: resumeModel, effort: resumeEffort, ultracode: resumeUltra, at: Date.now() };
  rememberBranch(childSid, { kind: fork ? 'fork' : 'resume', cwd, env: wslEnv, root: root.kind === 'wsl' ? { id: root.id, kind: 'wsl', distro: root.distro, user: root.user } : { id: 'win', kind: 'win' }, name: fork ? forkName : sessionInfo.name, model: resumeModel, effort: resumeEffort, ultracode: resumeUltra, permissionMode: sessionInfo.permission_mode, resumeSid: parentNow, fork: !!fork, file: histFile || '', anchor: '', from: fork ? parentNow : undefined });
  if (ws) sendAttachedTo(ws, resumeReq); else broadcastAttached();
  if (fork && (opts.model || opts.effort || typeof opts.ultracode === 'boolean')) {
    const changes = [];
    if (opts.model) changes.push('模型 ' + (displayModelName(resumeModel) || resumeModel));
    if (opts.effort) changes.push('思考强度 ' + resumeEffort);
    if (typeof opts.ultracode === 'boolean') changes.push('Ultracode ' + (resumeUltra ? '开启' : '关闭'));
    broadcast({ type: 'notice', text: '已 Fork 手机副本并应用：' + changes.join(' · ') + '（首轮对话后自动同步到桌面端侧栏）' }, { store: false });
  }
  spawnChild({ resume: sid, fork, newSid: fork ? childSid : undefined, cwd, model: resumeModel, permissionMode: sessionInfo.permission_mode, effort: resumeEffort, ultra: resumeUltra, root, baseFile: histFile || '', baseSid: sid });
  broadcast(sessionsPayload(), { store: false });
}

function startNewSession(cwdArg, opts = {}) {
  const raw = cwdArg && cwdArg.trim() ? cwdArg.trim() : '';
  // Linux 风格的路径（/home/...）表示在 WSL 里新建会话；Windows 路径按本机处理
  const root = raw.startsWith('/') ? findRootForCwd(raw) : winRoot();
  const cwd = raw.startsWith('/') ? raw : path.resolve(raw || CWD || os.homedir());
  if (!root || !cwdExistsIn(root, cwd)) { failAttach('目录不存在: ' + cwd); return; }
  const wslEnv = root.kind === 'wsl' ? ('WSL · ' + root.distro) : '';
  const model = opts.model || NEW_SESSION_MODEL;
  const effort = opts.effort || modelsInfo().default_effort;
  detachCurrent(); resetConversation();
  attachMode = 'child';
  childRoot = root;
  const sid = crypto.randomUUID(); // 预先分配：列表里马上能看到这个手机分支（CLI 要等第一条消息才写转录/发 init）
  sessionInfo = {
    session_id: sid, cwd, model: model.replace(/\[[^\]]*\]$/, ''), name: opts.name || '',
    permission_mode: opts.permissionMode && PERMISSION_MODES.includes(opts.permissionMode) ? opts.permissionMode : PERMISSION_MODE,
    env: wslEnv, effort, ultracode: !!opts.ultracode,
  };
  clearTranscript(); activityClear(true);
  childLaunch = { sid, cwd, env: wslEnv, root, name: opts.name || '', model, effort, ultracode: !!opts.ultracode, at: Date.now() };
  rememberBranch(sid, { kind: 'new', cwd, env: wslEnv, root: root.kind === 'wsl' ? { id: root.id, kind: 'wsl', distro: root.distro, user: root.user } : { id: 'win', kind: 'win' }, name: opts.name || '', model, effort, ultracode: !!opts.ultracode, permissionMode: sessionInfo.permission_mode, resumeSid: '', fork: false, file: '', anchor: '' });
  log('客户端新建会话:', cwd, '| model', model, '| effort', effort, opts.ultracode ? '| ultracode' : '', wslEnv ? '| ' + wslEnv : '');
  broadcastAttached();
  spawnChild({ cwd, model, permissionMode: sessionInfo.permission_mode, effort, root, name: opts.name || '', newSid: sid, ultra: !!opts.ultracode });
  broadcast(sessionsPayload(), { store: false });
}

// =====================================================================
// 会话操作（改名 / 置顶 / 归档 / 删除 / 移动分组 / fork / sidechat）、git / 文件 / 上下文用量、附件
// =====================================================================
function updateOverride(sid, patch) {
  if (!sid) return;
  const o = loadOverrides();
  o[sid] = { ...(o[sid] || {}), ...patch };
  saveOverrides();
}

/** 把 custom-title 行追加到转录文件（CLI 的 /rename 也是这么做的），续接/恢复时 CLI 会显示新名字。 */
function appendCustomTitle(sid, name) {
  if (!UUID_RE.test(String(sid || ''))) return false;
  try {
    const file = (mirror && mirror.sessionId === sid && mirror.file) || findTranscript(sid, sessionInfo.cwd || '');
    if (!file) return false;
    fs.appendFileSync(file, JSON.stringify({ type: 'custom-title', customTitle: name, sessionId: sid }) + '\n');
    return true;
  } catch { return false; }
}

/** 当前会话的根（Windows 本机 / 某个 WSL 发行版）。 */
function sessionRootFor(cwd) {
  return childRoot || (mirror && mirror.root) || (wait && wait.root) || findRootForCwd(cwd || sessionInfo.cwd || '') || winRoot();
}

/** 在会话的工作目录里异步执行一条命令（不阻塞事件循环）。返回 Promise<{ ok, out, err }>。 */
function runInSessionAsync(root, cwd, cmd, args, timeout = 8000) {
  return new Promise((resolve) => {
    const cb = (err, stdout, stderr) => {
      const out = stdout ? String(stdout) : '';
      const errStr = stderr ? String(stderr) : (err ? err.message : '');
      resolve({ ok: !err, out, err: errStr });
    };
    try {
      if (root && root.kind === 'wsl') {
        execFile('wsl.exe', ['-d', root.distro, '-u', root.user, '--cd', cwd, '--', cmd, ...args], { timeout, windowsHide: true, maxBuffer: 2 * 1024 * 1024 }, cb);
      } else {
        execFile(cmd, args, { cwd, timeout, windowsHide: true, maxBuffer: 2 * 1024 * 1024 }, cb);
      }
    } catch (e) { resolve({ ok: false, out: '', err: e.message }); }
  });
}

async function gitInfoForAsync(root, cwd) {
  const top = await runInSessionAsync(root, cwd, 'git', ['rev-parse', '--show-toplevel'], 5000);
  if (!top.ok) return { type: 'git', ok: false, error: (top.err || '不是 git 仓库').trim().split('\n')[0].slice(0, 200), cwd };
  const [branch, status, stat, statCached, gitLog] = await Promise.all([
    runInSessionAsync(root, cwd, 'git', ['rev-parse', '--abbrev-ref', 'HEAD'], 5000),
    runInSessionAsync(root, cwd, 'git', ['status', '--porcelain=v1', '-b'], 5000),
    runInSessionAsync(root, cwd, 'git', ['diff', '--stat', '--no-color'], 5000),
    runInSessionAsync(root, cwd, 'git', ['diff', '--cached', '--stat', '--no-color'], 5000),
    runInSessionAsync(root, cwd, 'git', ['log', '-6', '--pretty=format:%h%x09%s%x09%ar'], 5000),
  ]);
  let ahead = 0, behind = 0;
  const changes = [];
  for (const line of (status.out || '').split('\n')) {
    if (!line.trim()) continue;
    if (line.startsWith('## ')) {
      const a = /ahead (\d+)/.exec(line); const b = /behind (\d+)/.exec(line);
      if (a) ahead = Number(a[1]); if (b) behind = Number(b[1]);
      continue;
    }
    const m = /^(.{1,2}) (.+)$/.exec(line);
    if (m) changes.push({ status: m[1].trim(), path: m[2] });
  }
  const commits = (gitLog.out || '').split('\n').filter(Boolean).map((l) => { const [hash, subject, when] = l.split('\t'); return { hash, subject, when }; });
  return {
    type: 'git', ok: true, cwd, root: top.out.trim(),
    branch: (branch.out || '').trim(), ahead, behind, changes, commits,
    diffstat: ((stat.out || '') + (statCached.out || '')).trim().slice(0, 4000),
  };
}

function isAllowedGitCwd(candidate) {
  const s = String(candidate || '').trim();
  if (!s) return false;
  const norm = (x) => IS_WIN && !String(x).startsWith('/') ? path.resolve(String(x)).toLowerCase() : String(x).replace(/\/+$/, '');
  const want = norm(s);
  if (sessionInfo.cwd && norm(sessionInfo.cwd) === want) return true;
  if (CWD && norm(CWD) === want) return true;
  try {
    const projs = listProjects();
    if (projs && Array.isArray(projs.items) && projs.items.some((p) => p && p.cwd && norm(p.cwd) === want)) return true;
  } catch {}
  return false;
}

function realPathWithin(baseFs, targetFs) {
  try {
    const realBase = fs.realpathSync(baseFs);
    const realTarget = fs.realpathSync(targetFs);
    const norm = (x) => IS_WIN ? x.toLowerCase() : x;
    const rb = norm(realBase);
    const rt = norm(realTarget);
    const sep = rb.endsWith(path.sep) ? '' : path.sep;
    return rt === rb || rt.startsWith(rb + sep);
  } catch { return false; }
}

function sessionAbsPath(root, cwd, rel) {
  // 只允许访问会话工作目录内的真实路径（拒绝符号链接逃逸）
  if (root && root.kind === 'wsl') {
    const base = String(cwd || '').replace(/\/+$/, '');
    let p = String(rel || '').trim();
    if (!p) p = base;
    if (p.startsWith('~/')) p = root.linuxHome + p.slice(1);
    if (!p.startsWith('/')) p = base + '/' + p;
    p = path.posix.normalize(p);
    if (p !== base && !p.startsWith(base + '/')) return null;
    const baseFs = root.uncBase + base;
    const targetFs = root.uncBase + p;
    if (!realPathWithin(baseFs, targetFs)) return null;
    return { linux: p, fs: targetFs };
  }
  const base = path.resolve(cwd || '');
  const p = path.resolve(base, String(rel || '').trim() || '.');
  const norm = (x) => IS_WIN ? x.toLowerCase() : x;
  if (norm(p) !== norm(base) && !norm(p).startsWith(norm(base) + path.sep)) return null;
  if (!realPathWithin(base, p)) return null;
  return { linux: p, fs: p };
}

function listFilesInSession(root, cwd, rel) {
  const abs = sessionAbsPath(root, cwd, rel || '');
  if (!abs) return { type: 'files', ok: false, error: '路径超出工作目录', path: rel || '' };
  let entries = [];
  try {
    entries = fs.readdirSync(abs.fs, { withFileTypes: true }).map((d) => {
      let size = 0, mtime = 0;
      try { const st = fs.statSync(path.join(abs.fs, d.name)); size = st.size; mtime = st.mtimeMs; } catch {}
      return { name: d.name, dir: d.isDirectory(), size, mtime: Math.round(mtime) };
    });
  } catch (e) { return { type: 'files', ok: false, error: e.message, path: rel || '' }; }
  entries.sort((a, b) => (Number(b.dir) - Number(a.dir)) || a.name.localeCompare(b.name));
  if (entries.length > 400) entries = entries.slice(0, 400);
  const relOut = root && root.kind === 'wsl' ? (path.posix.relative(String(cwd || '').replace(/\/+$/, ''), abs.linux) || '') : (path.relative(path.resolve(cwd || ''), abs.fs) || '');
  return { type: 'files', ok: true, path: relOut, cwd, entries };
}

function readFileInSession(root, cwd, rel) {
  const abs = sessionAbsPath(root, cwd, rel);
  if (!abs) return { type: 'file', ok: false, error: '路径超出工作目录' };
  let st; try { st = fs.statSync(abs.fs); } catch (e) { return { type: 'file', ok: false, error: '文件不存在' }; }
  if (st.isDirectory()) return { type: 'file', ok: false, error: '这是目录' };
  if (st.size > 512 * 1024) return { type: 'file', ok: false, error: '文件太大（>512KB），手机上不预览' };
  let buf; try { buf = fs.readFileSync(abs.fs); } catch (e) { return { type: 'file', ok: false, error: e.message }; }
  const binary = buf.includes(0);
  if (binary) return { type: 'file', ok: false, error: '二进制文件，无法以文本显示', size: st.size };
  return { type: 'file', ok: true, path: rel, content: buf.toString('utf8'), size: st.size, truncated: false };
}

/**
 * 从转录文件估算上下文占用（只读/真同步会话拿不到 CLI 的 get_context_usage 时用）：
 * 从文件末尾向前分块回扫，取最近一条非侧链、非零 usage 的 assistant 行（input + cache_read + cache_create）。
 * 单次读 400KB 不够：长会话一行思考/工具输出就上百 KB，末尾可能只有非 usage 行，找不到就扩大块继续往前。
 */
function estimateContextFromTranscript(file) {
  if (!file) return null;
  let st; try { st = fs.statSync(file); } catch { return null; }
  let fd; try { fd = fs.openSync(file, 'r'); } catch { return null; }
  try {
    let pos = st.size;
    let chunk = 400 * 1024;
    while (pos > 0) {
      const start = Math.max(0, pos - chunk);
      const len = pos - start;
      const buf = Buffer.alloc(len);
      let n = 0; try { n = fs.readSync(fd, buf, 0, len, start); } catch { break; }
      let txt = buf.toString('utf8', 0, n);
      // 从中间截断时第一行不完整，丢掉（块按换行对齐后下一轮会完整读到）
      if (start > 0) { const nl = txt.indexOf('\n'); txt = nl >= 0 ? txt.slice(nl + 1) : ''; }
      const lines = txt.split('\n');
      for (let i = lines.length - 1; i >= 0; i--) {
        const line = lines[i];
        if (!line.includes('"usage"')) continue;
        let j; try { j = JSON.parse(line); } catch { continue; }
        const u = j && !j.isSidechain && j.type === 'assistant' && j.message && j.message.usage;
        if (!u || typeof u.input_tokens !== 'number') continue;
        const sum = (u.input_tokens || 0) + (u.cache_read_input_tokens || 0) + (u.cache_creation_input_tokens || 0);
        if (sum > 0) return sum; // 全零 usage 的合成/占位行不算
      }
      pos = start;
      chunk = Math.min(chunk * 4, 16 * 1024 * 1024);
    }
  } finally { try { fs.closeSync(fd); } catch {} }
  return null;
}

function ledgerFor(sid) {
  const dm = desktopMetaFor(sid);
  if (!dm || !dm.desktop_id) return null;
  const e = usageLedger().bySession.get(dm.desktop_id);
  if (!e) return null;
  return { cost_usd: e.cost, turns: e.turns, input: e.input, output: e.output, cache_read: e.cache_read, cache_write: e.cache_write, tools: Object.entries(e.tools).sort((a, b) => b[1] - a[1]).slice(0, 8).map(([name, count]) => ({ name, count })) };
}

/** 设置里给该模型配置的 auto-compact 窗口（/autocompact 写入 modelSettings[模型].autoCompactWindow，键不带 [1m] 后缀）；没有返回 0。 */
function autoCompactWindowFor(model) {
  const base = String(model || '').replace(/\[[^\]]*\]$/, '');
  if (!base) return 0;
  const files = [];
  try { const r = sessionRootFor(sessionInfo.cwd || ''); if (r && r.claude) files.push(r.claude + '/settings.json'); } catch {}
  const winFile = path.join(os.homedir(), '.claude', 'settings.json');
  if (!files.includes(winFile)) files.push(winFile);
  for (const f of files) {
    let s; try { s = JSON.parse(fs.readFileSync(f, 'utf8')); } catch { continue; }
    const ms = s && s.modelSettings;
    if (!ms || typeof ms !== 'object') continue;
    for (const k of Object.keys(ms)) {
      if (String(k).replace(/\[[^\]]*\]$/, '') !== base) continue;
      const w = Number(ms[k] && ms[k].autoCompactWindow);
      if (Number.isFinite(w) && w > 0) return w;
    }
  }
  return 0;
}

function buildContextUsageFromCli(data) {
  const cats = Array.isArray(data.categories) ? data.categories : [];
  const used = typeof data.totalTokens === 'number' ? data.totalTokens : cats.filter((c) => c.kind === 'used').reduce((s, c) => s + (c.tokens || 0), 0);
  const cliMax = typeof data.maxTokens === 'number' ? data.maxTokens : null;
  // 桌面端的实际上限是 auto-compact 窗口（如 /autocompact 400000）；CLI 报的 maxTokens 没算它时以设置为准
  const autoMax = autoCompactWindowFor(sessionInfo.model || lastTurnModel || NEW_SESSION_MODEL);
  const max = autoMax || cliMax;
  const override = !!(autoMax && cliMax !== autoMax);
  return {
    type: 'context_usage', estimated: false,
    used, max, percent: override ? (max ? Math.min(100, Math.round(used / max * 100)) : 0) : (typeof data.percentage === 'number' ? data.percentage : (max ? Math.round(used / max * 100) : 0)),
    autocompact_source: data.autocompactSource || (override ? 'settings' : ''),
    categories: cats.map((c) => ({ id: c.id || '', name: c.name || '', tokens: c.tokens || 0, kind: c.kind || 'used' })),
    grid: data.gridRows || null,
    ledger: ledgerFor(sessionInfo.session_id),
    session_id: sessionInfo.session_id,
  };
}

function estimateContextUsage() {
  const sid = sessionInfo.session_id;
  const file = (mirror && mirror.file) || (attachMode === 'waiting' && wait && wait.file) || (sid ? findTranscript(sid, sessionInfo.cwd || '') : null);
  // childContextUsed/childContextWindow 只对 child 模式有意义（本服务自己的子进程在 result 里报）；
  // 只读镜像/真同步是桌面端的进程，只能从转录估算，不能沿用上一个子进程的残留值
  let used = attachMode === 'child' ? childContextUsed : null;
  if (used == null && file) used = estimateContextFromTranscript(file);
  if (used == null) used = 0;
  const model = String(sessionInfo.model || lastTurnModel || NEW_SESSION_MODEL);
  const autoMax = autoCompactWindowFor(model);
  const max = autoMax || (attachMode === 'child' ? childContextWindow : null) || (model.includes('[1m]') ? 1000000 : 500000);
  return {
    type: 'context_usage', estimated: true,
    used, max, percent: max ? Math.min(100, Math.round(used / max * 100)) : 0,
    autocompact_source: autoMax ? 'settings' : '',
    categories: used ? [{ id: 'messages', name: '对话上下文（按最近一次用量估算）', tokens: used, kind: 'used' }] : [],
    grid: null, ledger: ledgerFor(sid), session_id: sid,
  };
}

function requestContextUsage() {
  if (attachMode === 'child' && child && childReady) {
    if (cliControl({ subtype: 'get_context_usage', detail: 'full' }, { prefix: 'ctx' })) return;
  }
  broadcast(estimateContextUsage());
}

/**
 * 附件本体存储：按内容 sha1 命名落盘到 ~/.claude-remote/attachments/<sha1>，
 * 事件里只带 {id, name, kind, mime} 元信息（base64 不进历史/广播，避免撑爆分页上限）；
 * 客户端需要看图时发 get_attachment {id} 按需取回。同一张图多次上传/回放共享同一个文件。
 */
function attachmentStoreDir() {
  const dir = path.join(CLAUDE_REMOTE_DIR, 'attachments');
  try { fs.mkdirSync(dir, { recursive: true }); } catch {}
  return dir;
}
/** 存一份附件（base64），返回内容 id；解码失败 / 空数据返回 ''。 */
function storeAttachmentData(data) {
  const raw = String(data || '');
  if (!raw) return '';
  let buf; try { buf = Buffer.from(raw, 'base64'); } catch { return ''; }
  if (!buf.length) return '';
  const id = crypto.createHash('sha1').update(buf).digest('hex');
  const file = path.join(attachmentStoreDir(), id);
  try { if (!fs.existsSync(file)) fs.writeFileSync(file, buf); } catch {}
  return id;
}
/** 按文件头猜图片 mime（附件库只按内容存，不记 mime；客户端拼 data URL 需要它）。 */
function decodeImageMime(base64) {
  const head = String(base64 || '').slice(0, 24);
  if (head.startsWith('/9j/')) return 'image/jpeg';
  if (head.startsWith('iVBOR')) return 'image/png';
  if (head.startsWith('R0lGOD')) return 'image/gif';
  if (head.startsWith('UklGR')) return 'image/webp';
  return 'application/octet-stream';
}
/** 按 id 取回附件 base64；没有这个文件返回 ''。 */
function loadAttachmentData(id) {
  if (!/^[0-9a-f]{40}$/i.test(String(id || ''))) return '';
  try { return fs.readFileSync(path.join(attachmentStoreDir(), String(id).toLowerCase())).toString('base64'); } catch { return ''; }
}
/** 附件元信息（给客户端的 user 事件用）：{id, name, kind, mime}。 */
function attachmentMetaOf(a, idx) {
  const mime = String(a.mime || '');
  const isImage = a.kind === 'image' || /^image\//.test(mime);
  const id = typeof a.id === 'string' && /^[0-9a-f]{40}$/i.test(a.id) ? a.id.toLowerCase() : storeAttachmentData(a.data);
  return { id, name: String(a.name || '附件').slice(0, 120), kind: isImage ? 'image' : 'file', mime };
}
/** 历史回放：从转录里的 image 块 / 附件结构还原附件元信息（把图片本体存进附件库拿 id）。 */
function attachmentMetaFromBlock(b) {
  if (!b || typeof b !== 'object') return null;
  if (b.type === 'image' || b.type === 'document') {
    const src = b.source || {};
    const data = typeof src.data === 'string' ? src.data : '';
    const mime = typeof src.media_type === 'string' && src.media_type ? src.media_type : (b.type === 'image' ? 'image/png' : '');
    const id = data ? storeAttachmentData(data) : '';
    return { id, name: typeof b.name === 'string' && b.name ? b.name.slice(0, 120) : (b.type === 'image' ? '图片' : '附件'), kind: b.type === 'image' ? 'image' : 'file', mime };
  }
  if (typeof b.attachment === 'object' && b.attachment) {
    const a = b.attachment; const mime = String(a.mime || '');
    return { id: typeof a.id === 'string' ? a.id : (typeof a.data === 'string' ? storeAttachmentData(a.data) : ''), name: String(a.name || '附件').slice(0, 120), kind: (a.kind === 'image' || /^image\//.test(mime)) ? 'image' : 'file', mime };
  }
  if (typeof b.name === 'string' && (typeof b.data === 'string' || typeof b.id === 'string')) {
    const mime = String(b.mime || '');
    return { id: typeof b.id === 'string' ? b.id : storeAttachmentData(b.data), name: b.name.slice(0, 120), kind: (b.kind === 'image' || /^image\//.test(mime)) ? 'image' : 'file', mime };
  }
  return null;
}

/** 附件落盘：返回保存后的路径（WSL 会话写到用户私有目录 ~/.claude-remote/uploads，Windows 写到 ~/.claude-remote/uploads）。 */
function saveAttachment(root, sid, att, idx) {
  const raw = String(att.name || ('附件' + (idx + 1)));
  const safe = raw.replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_').slice(0, 80) || ('附件' + (idx + 1));
  const data = Buffer.from(String(att.data || ''), 'base64');
  if (!data.length) return null;
  const name = Date.now().toString(36) + '-' + idx + '-' + safe;
  const sidPrefix = UUID_RE.test(String(sid || '')) ? String(sid).slice(0, 8) : 'misc';
  if (root && root.kind === 'wsl') {
    const dir = root.linuxHome + '/.claude-remote/uploads/' + sidPrefix;
    try { fs.mkdirSync(root.uncBase + dir, { recursive: true }); fs.writeFileSync(root.uncBase + dir + '/' + name, data); return { path: dir + '/' + name, name: raw, kind: att.kind || 'file' }; } catch { return null; }
  }
  const dir = path.join(CLAUDE_REMOTE_DIR, 'uploads', sidPrefix);
  try { fs.mkdirSync(dir, { recursive: true }); const p = path.join(dir, name); fs.writeFileSync(p, data); return { path: p, name: raw, kind: att.kind || 'file' }; } catch { return null; }
}

/** 把带附件的 user_message 变成 CLI 的内容块数组（图片直接给 image 块，其他文件落盘并给出路径）。 */
function buildUserContent(root, sid, text, attachments) {
  const blocks = [];
  const notes = [];
  const list = Array.isArray(attachments) ? attachments.slice(0, 8) : [];
  list.forEach((att, i) => {
    if (!att || typeof att.data !== 'string') return;
    const mime = String(att.mime || '');
    const isImage = (att.kind === 'image' || /^image\//.test(mime)) && /^image\/(png|jpe?g|gif|webp)$/i.test(mime || 'image/png');
    if (isImage && attachMode === 'child') {
      blocks.push({ type: 'image', source: { type: 'base64', media_type: mime || 'image/png', data: att.data } });
    } else {
      const saved = saveAttachment(root, sid, att, i);
      if (saved) notes.push((isImage ? '图片' : '文件') + '「' + saved.name + '」已保存到：' + saved.path);
    }
  });
  let body = text || '';
  if (notes.length) body = (body ? body + '\n\n' : '') + '[用户从手机上传了附件]\n' + notes.map((n) => '- ' + n).join('\n');
  if (body) blocks.unshift({ type: 'text', text: body });
  return blocks;
}

/** 侧聊（不写入主对话、不带工具副作用的小问题）：子进程用 CLI 的 side_question 控制请求；其他模式起一个临时 CLI（--no-session-persistence）问一次。 */
function sideQuestion(ws, msg) {
  const requestId = String(msg.request_id || ('side-' + crypto.randomUUID()));
  const question = String(msg.question || '').trim();
  if (!question) return;
  const history = Array.isArray(msg.history) ? msg.history.filter((h) => h && typeof h.question === 'string').map((h) => ({ question: String(h.question), response: String(h.response || '') })) : [];
  const fresh = msg.fresh === true; // 旁聊「新对话」：不继承主会话上下文（也不走主 child 的 side_question）
  if (!fresh && attachMode === 'child' && child && childReady && sessionInfo.session_id) {
    const ok = cliControl({ subtype: 'side_question', question, history }, { prefix: 'side', clientReq: requestId, question });
    if (ok) return;
  }
  // 真同步 / 只读 / 无子进程：走常驻旁聊子进程（--resume 主会话 --fork-session --no-session-persistence；fresh 时不 resume），
  // 问题走 stdin JSON 的 side_question，带 history 可连续追问，不写入主对话转录。
  if (sessionInfo.session_id) { askSideChild(ws, requestId, question, history, fresh); return; }
  sendTo(ws, { type: 'sidechat_reply', request_id: requestId, question, answer: '', error: '请先打开一个会话再旁聊' });
}

// =====================================================================
// 客户端 → 服务端
// =====================================================================
const MIRROR_HINT = '当前会话只读（找不到消息管道或令牌）：请在桌面端操作；或点「续接副本」创建副本后由手机控制。';
const LIVE_HINT_INTERRUPT = '真同步模式下无法从手机中断原会话的生成，请在桌面端点停止；或在手机「续接副本」后由手机控制。';
const LIVE_HINT_MODE = '真同步模式下，权限模式由桌面端原会话进程持有，手机端只能查看不能修改；请在桌面端切换，或点「续接副本」后在手机切换。';

/** 处理手机端的审批回复（前台会话、以及经 inCtx 切进后台会话上下文后的统一入口）。 */
function handlePermissionResponse(ws, msg, id) {
  const pending = pendingPermissions.get(id);
  if (!pending) { if (ws) sendTo(ws, { type: 'permission_resolved', request_id: id, allow: false, expired: true }); return; }
  pendingPermissions.delete(id);
  broadcast(sessionsPayload(), { store: false });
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
    return;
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
}

function handleClientMessage(ws, msg) {
  if (!msg || typeof msg !== 'object') return;
  switch (msg.type) {
    case 'list_session_dirs':
      sendTo(ws, sessionDirsPayload());
      break;
    case 'list_sessions':
      if (msg.staged) {
        sendTo(ws, sessionDirsPayload());
        setImmediate(() => { if (ws.readyState === 1) sendTo(ws, sessionsPayload()); });
      } else {
        sendTo(ws, sessionsPayload());
      }
      break;
    case 'attach_session': {
      const fopts = {};
      if (typeof msg.model === 'string' && msg.model.trim()) fopts.model = msg.model.trim();
      if (typeof msg.effort === 'string' && ['low', 'medium', 'high', 'xhigh', 'max'].includes(msg.effort.trim().toLowerCase())) fopts.effort = msg.effort.trim().toLowerCase();
      if (typeof msg.ultracode === 'boolean') fopts.ultracode = msg.ultracode;
      attachSession(String(msg.session_id || ''), !!msg.fork, fopts, ws, msg);
      break;
    }
    case 'load_history': {
      const beforeFp = typeof msg.before_fp === 'string' ? msg.before_fp : '';
      let beforeSeq = Number(msg.before_seq) || 0;
      let byFp = false;
      // 内容指纹定位页边界：手机本地缓存的 seq 可能来自旧一次转录编号（服务端重建后 seq 会重排），
      // 用缓存最早一条事件的 fp 定位当前转录里同一条内容的位置更可靠，定位不到再退回 before_seq。
      if (beforeFp) {
        // 取这条内容在转录里最早出现的位置：翻页要的是它之前的更早事件，取最后一次会把这条自己又发回来
        const at = transcript.findIndex((e) => e && e._f === beforeFp);
        if (at >= 0) { beforeSeq = (transcript[at] && transcript[at].seq) || 0; byFp = true; }
      }
      const limit = Math.max(20, Math.min(500, Number(msg.limit) || INITIAL_HISTORY_EVENTS));
      sendTo(ws, { type: 'history_more', session_id: sessionInfo.session_id, ...historyPage({ beforeSeq, limit }), ...(byFp ? { by_fp: true } : {}) });
      break;
    }
    case 'get_attachment': {
      const id = String(msg.id || msg.attachment_id || '');
      const data = loadAttachmentData(id);
      const mime = decodeImageMime(data);
      sendTo(ws, { type: 'attachment_data', id, data, ok: !!data, mime, ...(msg.request_id ? { request_id: String(msg.request_id) } : {}) });
      break;
    }
    case 'new_session':
      startNewSession(typeof msg.cwd === 'string' ? msg.cwd : '', {
        model: typeof msg.model === 'string' && msg.model ? msg.model : '',
        effort: typeof msg.effort === 'string' && msg.effort ? msg.effort : '',
        ultracode: !!msg.ultracode,
        permissionMode: typeof msg.permission_mode === 'string' ? msg.permission_mode : '',
        name: typeof msg.name === 'string' ? msg.name.trim().slice(0, 120) : '',
      });
      break;
    case 'user_message': {
      const text = typeof msg.text === 'string' ? msg.text.trim() : '';
      const attachments = Array.isArray(msg.attachments)
        ? msg.attachments.filter((a) => a && typeof a.data === 'string' && a.data.length <= 16 * 1024 * 1024).slice(0, 8)
        : [];
      if (!text && !attachments.length) return;
      if (attachMode === 'waiting') { sendTo(ws, { type: 'notice', text: WAIT_HINT }); return; }
      if (attachMode === 'mirror') { sendTo(ws, { type: 'notice', text: MIRROR_HINT }); return; }
      // 斜杠命令（/effort /model /compact …）：只有手机自己的子进程（child）会执行；真同步走 cc-msg 管道注入原会话时
      // CLI 会把它当成普通文本（"Another Claude session sent a message: /effort max"），所以在这里拦下并说明。
      if (attachMode === 'live' && /^\/[A-Za-z0-9_:.-]+(?:\s|$)/.test(text)) {
        sendTo(ws, { type: 'notice', text: '真同步模式下斜杠命令不会在原会话执行（管道注入会被当成普通文本）；请在桌面端输入，或点「续接副本」后在手机使用 / 命令' });
        return;
      }
      const attMeta = attachments.map((a, i) => attachmentMetaOf(a, i));
      if (attachMode === 'live') {
        if (!mirror || !mirror.token) { sendTo(ws, { type: 'notice', text: MIRROR_HINT }); return; }
        try { desktopCache.at = 0; } catch {}
        const dmNow = desktopMetaFor(sessionInfo.session_id) || {};
        const livePerm = dmNow.permissionMode || sessionInfo.permission_mode || '';
        if (livePerm && livePerm !== sessionInfo.permission_mode) { sessionInfo.permission_mode = livePerm; emitSessionEvent(); }
        if (livePerm === 'bypassPermissions') {
          sendTo(ws, { type: 'notice', text: '提示：桌面端当前是「绕过权限 (bypassPermissions)」模式，跨会话消息会被桌面端扣留（held）。请在桌面端切到「自动判断 / 接受编辑 / 默认审批」放行，或点「Fork 副本」由手机接管。' });
        }
        let liveText = text;
        if (attachments.length) {
          const notes = [];
          attachments.forEach((a, i) => { const saved = saveAttachment(mirror.root || winRoot(), sessionInfo.session_id, a, i); if (saved) notes.push((attMeta[i].kind === 'image' ? '图片' : '文件') + '「' + saved.name + '」已保存到：' + saved.path); });
          liveText = (liveText ? liveText + '\n\n' : '') + '[用户从手机上传了附件]\n' + notes.map((n) => '- ' + n).join('\n');
        }
        turnAnchor = Date.now();
        if (!runningTools.size) emitActivity({ kind: 'thinking', label: 'Thinking', since: turnAnchor });
        // 管道注入的帧会被 CLI 记成 peer 消息：正文前加一段“用户本人手机端消息”的说明，并带 from 来源名，
        // 避免模型误用 SendMessage 把回复发到别的会话。手机端回显只显示用户原文（前缀不进 transcript/broadcast）。
        pipeInject(mirror, PHONE_MSG_PREFIX + liveText, { from: PHONE_PEER_FROM }).then((r) => {
          if (r.ok) {
            log('已通过管道向原会话注入消息:', liveText.slice(0, 40));
            // 立即回显用户气泡（带去重）：避免 CLI 延迟落盘或不同版本转录格式差异导致手机端看不见已发消息
            const ev = { type: 'user', text: liveText, peer: true, ...(attMeta.length ? { attachments: attMeta } : {}) };
            if (!isDupMirrorUser(ev)) broadcast(ev);
          } else {
            log('管道注入失败:', r.error);
            broadcast({ type: 'notice', text: '发送到原会话失败：' + (r.error || '未知错误') + '。可点「续接副本」后由手机控制。' });
          }
        });
        return;
      }
      if (attachMode !== 'child') { sendTo(ws, { type: 'notice', text: '请先在会话列表里选择一个会话' }); return; }
      busy = true;
      if (!child) spawnChild({ resume: sessionInfo.session_id || undefined, cwd: sessionInfo.cwd, model: sessionInfo.model || undefined, permissionMode: sessionInfo.permission_mode || PERMISSION_MODE, effort: sessionInfo.effort || undefined, root: childRoot || winRoot() });
      turnAnchor = Date.now();
      emitActivity({ kind: 'thinking', label: 'Thinking', since: turnAnchor });
      const content = buildUserContent(childRoot || winRoot(), sessionInfo.session_id, text, attachments);
      const msgUuid = UUID_RE.test(String(msg.client_id || '')) ? String(msg.client_id) : crypto.randomUUID();
      broadcast({ type: 'user', text: text || (attMeta.length ? '（已发送附件）' : ''), attachments: attMeta, msg_id: msgUuid });
      rememberMark(msgUuid, '', text || '', attMeta.length > 0);
      const ok = writeCli({ type: 'user', uuid: msgUuid, message: { role: 'user', content } });
      if (!ok) broadcast({ type: 'notice', text: '发送失败：Claude 进程未就绪' });
      broadcast({ type: 'status', state: 'busy' });
      break;
    }
    case 'message_action':
      handleMessageAction(ws, msg);
      break;
    case 'permission_response': {
      const id = msg.request_id;
      // 后台会话发来的审批请求：它不在当前全局上下文里，按登记时的 sid 路由回那个上下文
      const hitSid = pendingSidOfRequest(id);
      if (hitSid && !(attachMode === 'child' && sessionInfo.session_id === hitSid) && parkedCtxs.has(hitSid)) {
        inCtx(hitSid, () => handlePermissionResponse(ws, msg, id));
        return;
      }
      handlePermissionResponse(ws, msg, id);
      break;
    }
    case 'permission_release': {
      // “在桌面端处理”：释放 hook 审批（回 {}，不做决策），桌面端会弹原生审批框
      const pending = pendingPermissions.get(msg.request_id);
      if (!pending || pending.source !== 'hook') return;
      pendingPermissions.delete(msg.request_id);
      try { pending.respond(null); } catch {}
      broadcast({ type: 'permission_resolved', request_id: msg.request_id, allow: false, released: true });
      broadcast(sessionsPayload(), { store: false });
      break;
    }
    case 'interrupt': {
      if (attachMode === 'waiting') { sendTo(ws, { type: 'notice', text: WAIT_HINT }); break; }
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
          broadcast(sessionsPayload(), { store: false });
          broadcast({ type: 'notice', text: '已中断当前任务' });
          break;
        }
        // 2) 否则通过消息管道发 priority:"now" 帧：CLI 会立即中止正在生成的回合
        mirror.lastStopText = REMOTE_STOP_TEXT;
        pipeInject(mirror, REMOTE_STOP_TEXT, { priority: 'now', from: PHONE_PEER_FROM }).then((r) => {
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
      if (attachMode === 'waiting') { sendTo(ws, { type: 'notice', text: WAIT_HINT }); break; }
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
    case 'list_projects':
      sendTo(ws, listProjects());
      break;
    case 'get_git': {
      const reqCwd = typeof msg.cwd === 'string' && msg.cwd ? msg.cwd : '';
      const cwd = reqCwd ? (isAllowedGitCwd(reqCwd) ? reqCwd : '') : (sessionInfo.cwd || CWD);
      if (!cwd) { sendTo(ws, { type: 'git', ok: false, error: '不允许查询非会话工作目录的 Git 状态', cwd: reqCwd }); break; }
      const root = reqCwd ? (findRootForCwd(cwd) || winRoot()) : sessionRootFor(cwd);
      gitInfoForAsync(root, cwd).then((res) => sendTo(ws, res)).catch((e) => sendTo(ws, { type: 'git', ok: false, error: e.message, cwd }));
      break;
    }
    case 'list_files': {
      const root = sessionRootFor(sessionInfo.cwd);
      sendTo(ws, listFilesInSession(root, sessionInfo.cwd || CWD, typeof msg.path === 'string' ? msg.path : ''));
      break;
    }
    case 'read_file': {
      const root = sessionRootFor(sessionInfo.cwd);
      sendTo(ws, readFileInSession(root, sessionInfo.cwd || CWD, String(msg.path || '')));
      break;
    }
    case 'get_context_usage':
      requestContextUsage();
      break;
    case 'rename_session': {
      const sid = String(msg.session_id || sessionInfo.session_id || '');
      const name = String(msg.name || '').trim().slice(0, 120);
      if (!sid || !name) { sendTo(ws, { type: 'notice', text: '会话 ID 或标题为空' }); break; }
      updateOverride(sid, { title: name });
      appendCustomTitle(sid, name);
      if (sessionInfo.session_id === sid) { sessionInfo.name = name; emitSessionEvent(); }
      broadcast({ type: 'notice', text: `已重命名会话：${name}` });
      broadcast(sessionsPayload(), { store: false });
      break;
    }
    case 'pin_session': {
      const sid = String(msg.session_id || sessionInfo.session_id || '');
      if (!sid) break;
      updateOverride(sid, { pinned: !!msg.pinned });
      broadcast(sessionsPayload(), { store: false });
      break;
    }
    case 'archive_session': {
      const sid = String(msg.session_id || sessionInfo.session_id || '');
      if (!sid) break;
      updateOverride(sid, { archived: !!msg.archived });
      broadcast(sessionsPayload(), { store: false });
      break;
    }
    case 'move_session': {
      const sid = String(msg.session_id || sessionInfo.session_id || '');
      if (!sid) break;
      updateOverride(sid, { group_id: String(msg.group_id || '__none') });
      broadcast(sessionsPayload(), { store: false });
      break;
    }
    case 'delete_session': {
      const sid = String(msg.session_id || sessionInfo.session_id || '');
      if (!sid) break;
      updateOverride(sid, { deleted: true });
      if (branchInfoFor(sid)) forgetBranch(sid); // 手机分支：从列表移除
      if (parkedCtxs.has(sid)) killParkedCtx(sid, '删除会话');
      if (sessionInfo.session_id === sid && attachMode !== 'none') {
        detachCurrent({ keep: false }); resetConversation();
        broadcastAttached();
      }
      broadcast({ type: 'notice', text: '已从列表移除该会话（仅本服务隐藏，桌面端原记录与转录文件未改动）' });
      broadcast(sessionsPayload(), { store: false });
      break;
    }
    case 'fork_session': {
      const sid = String(msg.session_id || sessionInfo.session_id || '');
      if (!sid) break;
      const fopts = {};
      if (typeof msg.model === 'string' && msg.model.trim()) fopts.model = msg.model.trim();
      if (typeof msg.effort === 'string' && ['low', 'medium', 'high', 'xhigh', 'max'].includes(msg.effort.trim().toLowerCase())) fopts.effort = msg.effort.trim().toLowerCase();
      if (typeof msg.ultracode === 'boolean') fopts.ultracode = msg.ultracode;
      attachSession(sid, true, fopts);
      break;
    }
    case 'import_to_desktop': {
      const sid = String(msg.session_id || sessionInfo.session_id || '');
      if (!sid) break;
      autoImportToDesktop(sid, { force: true, silent: false, ws });
      break;
    }
    case 'set_model': {
      const model = String(msg.model || '').trim();
      if (!model) break;
      if (attachMode !== 'child' || !child) { sendTo(ws, { type: 'notice', text: attachMode === 'waiting' ? WAIT_HINT : '只有手机控制的会话（续接/新建）才能切换模型；只读镜像与真同步跟随桌面端' }); break; }
      const ok = cliControl({ subtype: 'set_model', model }, { prefix: 'model', model });
      if (!ok) sendTo(ws, { type: 'notice', text: 'Claude 进程未就绪，无法切换模型' });
      else { sessionInfo.model = model.replace(/\[[^\]]*\]$/, ''); emitSessionEvent(); }
      break;
    }
    case 'set_effort': {
      const effort = String(msg.effort || '').trim().toLowerCase();
      if (!['low', 'medium', 'high', 'xhigh', 'max'].includes(effort)) { sendTo(ws, { type: 'notice', text: '不支持的思考强度: ' + effort }); break; }
      if (attachMode !== 'child' || !child) {
        sendTo(ws, { type: 'notice', text: attachMode === 'live' ? '真同步模式下思考强度由桌面端原会话持有，手机只能查看不能修改' : '当前会话不能修改思考强度' });
        break;
      }
      const ok = sendFlagSettings({ effortLevel: effort });
      if (!ok) sendTo(ws, { type: 'notice', text: 'Claude 进程未就绪' });
      else { sessionInfo.effort = effort; emitSessionEvent(); }
      break;
    }
    case 'set_ultracode': {
      if (attachMode !== 'child' || !child) {
        sendTo(ws, { type: 'notice', text: attachMode === 'live' ? '真同步模式下 Ultracode 由桌面端原会话持有，手机只能查看' : '当前会话不能切换 Ultracode' });
        break;
      }
      const on = !!msg.enabled;
      const ok = sendFlagSettings({ ultracode: on });
      if (!ok) sendTo(ws, { type: 'notice', text: 'Claude 进程未就绪' });
      else { sessionInfo.ultracode = on; emitSessionEvent(); }
      break;
    }
    case 'sidechat_ask':
      sideQuestion(ws, msg);
      break;
    case 'sidechat_new':
      // 旁聊「新对话」：回收常驻旁聊子进程（不动主会话/主 child）；客户端清空本地旁聊历史后，下一条带 fresh:true 的问会起空白子进程
      killSideChild();
      sendTo(ws, { type: 'sidechat_new_ok', request_id: msg.request_id || '' });
      break;
    case 'ping':
      sendTo(ws, { type: 'pong' });
      break;
  }
}

// ---------- HTTP + WebSocket（默认本机 + Tailscale；可配置启用局域网） ----------
const PUBLIC_DIR = path.join(__dirname, 'public');
function isTailscaleIPv4(ip) {
  const m = /^100\.(\d+)\.(\d+)\.(\d+)$/.exec(String(ip || ''));
  if (!m) return false;
  const second = Number(m[1]);
  return second >= 64 && second <= 127;
}
function networkIPv4Summary() {
  const tailscale = [];
  const lan = [];
  for (const list of Object.values(os.networkInterfaces())) {
    for (const ni of list || []) {
      if (ni.family !== 'IPv4' || ni.internal) continue;
      if (isTailscaleIPv4(ni.address)) tailscale.push(ni.address);
      else lan.push(ni.address);
    }
  }
  return { tailscale: [...new Set(tailscale)], lan: [...new Set(lan)] };
}
function resolveBindHosts() {
  const { tailscale } = networkIPv4Summary();
  const m = HOST_MODE.toLowerCase();
  if (m === '0.0.0.0' || m === 'all' || m === '*') return ['0.0.0.0'];
  if (m === '127.0.0.1' || m === 'localhost' || m === 'loopback') return ['127.0.0.1'];
  if (m === 'lan') return ['0.0.0.0'];
  if (m === 'auto' || m === 'tailscale') {
    if (ALLOW_LAN) return ['0.0.0.0'];
    return [...new Set(['127.0.0.1', ...tailscale])];
  }
  return [...new Set(['127.0.0.1', HOST_MODE])];
}
function allowedHostSet() {
  const { tailscale, lan } = networkIPv4Summary();
  const s = new Set(['127.0.0.1', 'localhost', '[::1]', ...tailscale, ...ALLOWED_HOSTS]);
  if (ALLOW_LAN || HOST_MODE === '0.0.0.0' || HOST_MODE === 'lan' || HOST_MODE === 'all') {
    for (const ip of lan) s.add(ip);
  }
  if (HOST_MODE && !['auto', 'tailscale', 'loopback', 'lan', 'all', '0.0.0.0', '*'].includes(HOST_MODE.toLowerCase())) {
    s.add(HOST_MODE.toLowerCase());
  }
  return s;
}
function isHostAllowed(req) {
  const raw = String(req.headers.host || '').trim().toLowerCase();
  if (!raw) return true;
  if (ALLOWED_HOSTS.has(raw)) return true;
  const hostOnly = raw.startsWith('[') ? raw.slice(0, raw.indexOf(']') + 1) : raw.split(':')[0];
  return allowedHostSet().has(hostOnly);
}
function isUpgradeAllowed(req) {
  if (!isHostAllowed(req)) return false;
  const orig = String(req.headers.origin || '').trim();
  if (!orig) return true; // 原生客户端（如 Android OkHttp）不带 Origin
  try {
    const u = new URL(orig);
    const reqHost = String(req.headers.host || '').trim().toLowerCase();
    if (u.host.toLowerCase() === reqHost) return true;
    if (ALLOWED_ORIGINS.has(u.origin.toLowerCase()) || ALLOWED_ORIGINS.has(u.host.toLowerCase())) return true;
    return false;
  } catch { return false; }
}

const AUTH_FAIL_WINDOW_MS = 10 * 60 * 1000;
const AUTH_LOCK_MS = 10 * 60 * 1000;
const AUTH_MAX_FAILS = 5;
const MAX_UNAUTH_CONNS = 16;
const authFailsByIp = new Map();
let unauthConns = 0;

function checkAuthRateLimit(ip) {
  const rec = authFailsByIp.get(ip);
  if (!rec) return { blocked: false };
  const now = Date.now();
  if (rec.lockedUntil && now < rec.lockedUntil) return { blocked: true, retryAfterMs: rec.lockedUntil - now };
  if (now - rec.firstAt > AUTH_FAIL_WINDOW_MS) { authFailsByIp.delete(ip); return { blocked: false }; }
  return { blocked: false };
}
function recordAuthFail(ip) {
  const now = Date.now();
  let rec = authFailsByIp.get(ip);
  if (!rec || now - rec.firstAt > AUTH_FAIL_WINDOW_MS) rec = { count: 0, firstAt: now, lockedUntil: 0 };
  rec.count++;
  if (rec.count >= AUTH_MAX_FAILS) rec.lockedUntil = now + AUTH_LOCK_MS;
  authFailsByIp.set(ip, rec);
  if (authFailsByIp.size > 1000) {
    for (const [k, v] of authFailsByIp) {
      if (now - v.firstAt > AUTH_FAIL_WINDOW_MS && (!v.lockedUntil || now >= v.lockedUntil)) authFailsByIp.delete(k);
    }
  }
}

function handleHttpRequest(req, res) {
  let url;
  try { url = new URL(req.url || '/', 'http://127.0.0.1'); }
  catch { sendJson(res, 400, { ok: false, error: 'bad url' }); return; }

  if (url.pathname === '/hook/permission') {
    handleHookHttp(req, res, url).catch((e) => { log('hook 处理出错:', e.message); sendJson(res, 200, {}); });
    return;
  }
  if (url.pathname === '/health') {
    const trustedLocal = isLoopbackRemote(req) && isLoopbackHostHeader(req) && !hasForeignOrigin(req);
    const hasSecret = HOOK_SECRET && timingSafeStrEqual(String(req.headers['x-hook-secret'] || ''), HOOK_SECRET);
    const hasToken = timingSafeStrEqual(String(req.headers['x-auth-token'] || ''), TOKEN);
    if (!trustedLocal && !hasSecret && !hasToken) {
      sendJson(res, 200, { ok: true, service: 'claude-remote' });
      return;
    }
    sendJson(res, 200, {
      ok: true, service: 'claude-remote', pid: process.pid, followDesktop: FOLLOW_DESKTOP,
      host: HOST_MODE, allowLan: ALLOW_LAN, tokenHash: TOKEN_HASH,
      scriptPath: __filename, scriptMtime: SCRIPT_MTIME, mode: attachMode,
      session_id: sessionInfo.session_id, busy, hasChild: !!child,
      parked: [...parkedCtxs.entries()].map(([sid, c]) => ({ session_id: sid, busy: !!c.busy, hasChild: !!c.child && !c.child.__killed })),
      hasPipe: !!(mirror && mirror.token), hookInstalled: hookInstalled(),
      wslHookInstalled: wslRoots().map((r) => ({ distro: r.distro, installed: hookInstalled(r) })),
      wslRoots: wslRoots().length, hookHits, clients: clients.size, cwd: sessionInfo.cwd || CWD, platform: process.platform,
    });
    return;
  }
  if (url.pathname === '/shutdown' && req.method === 'POST') {
    if (!verifyLocalControlAuth(req, url)) { sendJson(res, 403, { ok: false }); return; }
    sendJson(res, 200, { ok: true });
    log('收到本机 /shutdown 请求，正在退出…');
    setTimeout(shutdown, 60);
    return;
  }
  if (url.pathname === '/' || url.pathname === '/index.html') {
    if (!isHostAllowed(req)) { res.writeHead(403); res.end('forbidden host'); return; }
    try {
      const html = fs.readFileSync(path.join(PUBLIC_DIR, 'index.html'));
      res.writeHead(200, { 'content-type': 'text/html; charset=utf-8', 'x-frame-options': 'DENY', 'x-content-type-options': 'nosniff' });
      res.end(html);
      return;
    } catch {}
  }
  res.writeHead(404); res.end('not found');
}

const wss = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024 });
wss.on('error', (e) => log('wss error:', e.message));

function cleanupWsSidePending(ws) {
  for (const [id, p] of [...sidePending.entries()]) {
    if (p.ws === ws) {
      sidePending.delete(id);
      if (p.timer) clearTimeout(p.timer);
    }
  }
}

wss.on('connection', (ws, req) => {
  const remoteIp = req.socket.remoteAddress || 'unknown';
  log('ws 连接建立, from', remoteIp);
  ws.__alive = true;
  ws.on('pong', () => { ws.__alive = true; });
  ws.on('error', (e) => log('ws client error:', e.message));
  let authed = false;
  let unauthTracked = true;
  unauthConns++;
  const releaseUnauth = () => { if (unauthTracked) { unauthTracked = false; unauthConns = Math.max(0, unauthConns - 1); } };
  const authTimer = setTimeout(() => { if (!authed) ws.close(4001, 'auth timeout'); }, 10000);

  ws.on('message', (data) => {
    let msg; try { msg = JSON.parse(data.toString()); } catch { return; }
    if (!authed) {
      const lim = checkAuthRateLimit(remoteIp);
      if (lim.blocked) {
        sendTo(ws, { type: 'auth_failed', retry_after_ms: lim.retryAfterMs });
        ws.close(4029, 'too many attempts');
        return;
      }
      if (msg.type === 'auth' && typeof msg.token === 'string' && timingSafeStrEqual(msg.token, TOKEN)) {
        authFailsByIp.delete(remoteIp);
        authed = true; clearTimeout(authTimer); releaseUnauth(); clients.add(ws);
        log('客户端已认证, 当前在线', clients.size);
        const mi = modelsInfo();
        sendTo(ws, { type: 'hello', cwd: CWD, default_cwd: CWD, active: attachMode !== 'none' ? sessionInfo.session_id : '', busy, mode: attachMode, platform: process.platform, models: mi.models, efforts: mi.efforts, default_effort: mi.default_effort, default_model: mi.default_model });
        sendTo(ws, sessionDirsPayload());
        const skipAutoAttach = !!(msg.reconnect && typeof msg.screen === 'string' && msg.screen && msg.screen !== 'chat');
        if (attachMode !== 'none' && !skipAutoAttach) {
          sendAttachedTo(ws, msg);
        }
        setImmediate(() => { if (ws.readyState === 1) sendTo(ws, sessionsPayload()); });
      } else {
        recordAuthFail(remoteIp);
        sendTo(ws, { type: 'auth_failed' });
        ws.close(4003, 'bad token');
      }
      return;
    }
    try { handleClientMessage(ws, msg); } catch (e) { log('处理客户端消息出错:', e.message); }
  });
  const onLeave = () => {
    clearTimeout(authTimer);
    releaseUnauth();
    cleanupWsSidePending(ws);
    clients.delete(ws);
    if (clients.size === 0) { releaseHookPendings('手机已断开'); killSideChild(); }
  };
  ws.on('close', onLeave);
  ws.on('error', onLeave);
});

// WebSocket 心跳：每 30 秒 ping 一次，清理半开死连接，避免审批一直卡在等待已断线的手机
const wsHeartbeatTimer = setInterval(() => {
  for (const c of [...clients]) {
    if (c.__alive === false) { try { c.terminate(); } catch {} continue; }
    c.__alive = false;
    try { c.ping(); } catch { try { c.terminate(); } catch {} }
  }
}, 30000);
if (wsHeartbeatTimer.unref) wsHeartbeatTimer.unref();

// 监听所有桌面端/终端活跃会话的状态：任意正在跑的会话从 busy 变为 idle（或退出）时，向在线客户端推送完成提醒
// 顺带清理过期的已结束后台任务（超过 BG_DONE_TTL_MS 自动消失；在运行中的任务不受影响）
let trackedBusySessions = new Map();
setInterval(() => {
  try {
    const before = bgTasks.size;
    bgPrune();
    if (bgTasks.size !== before) { bgChanged = true; flushBg(); }
  } catch {}
  try {
    const now = Date.now();
    for (const [sid, ctx] of [...parkedCtxs]) {
      if (ctx.busy || ctx.pendingAttach || (ctx.childLaunch && ctx.childLaunch.sid === sid)) continue;
      const idleAt = ctx.idleAt || ctx.lastAt || ctx.parkedAt || now;
      if (now - idleAt > PARK_IDLE_TTL_MS) killParkedCtx(sid, '空闲超时');
    }
  } catch {}
  if (clients.size === 0) { trackedBusySessions.clear(); return; }
  try {
    const lives = listLiveSessions();
    const nowBusy = new Map();
    for (const s of lives) {
      if (s.status === 'busy') nowBusy.set(s.sessionId, { name: s.name || '', cwd: s.cwd || '' });
    }
    for (const [sid, info] of trackedBusySessions) {
      if (!nowBusy.has(sid)) {
        emitSessionCompleted(sid, info.name, baseNameOf(info.cwd), false);
      }
    }
    trackedBusySessions = nowBusy;
  } catch {}
}, 3000);

let desktopWatchTimer = null;
function startDesktopWatchdog() {
  if (!FOLLOW_DESKTOP) return;
  let missed = 0;
  let checking = false;
  log('已启用随桌面端模式（--follow-desktop）：桌面端关闭后桥接服务将同步退出');
  desktopWatchTimer = setInterval(() => {
    if (checking) return;
    checking = true;
    try { reconcileDesktopForkLinks(); } catch {}
    try { reconcileWslDesktopRecords(); } catch {}
    isClaudeDesktopRunning((state) => {
      checking = false;
      if (state === 'running') { missed = 0; return; }
      if (state === 'unknown') return; // 探测超时/出错不计为桌面端已退出
      missed++;
      if (missed >= 2) {
        log('检测到 Claude 桌面端已关闭，桥接服务同步退出');
        shutdown();
      }
    });
  }, 5000);
  if (desktopWatchTimer.unref) desktopWatchTimer.unref();
}

const httpServers = [];
const bindHosts = resolveBindHosts();
let startedCount = 0;
let bootDone = false;

function onAllListening() {
  if (bootDone) return;
  bootDone = true;
  const { tailscale, lan } = networkIPv4Summary();
  const lanExposed = bindHosts.includes('0.0.0.0');
  console.log('==============================================');
  console.log(' Claude 远程桥接服务已启动');
  console.log(' 监听模式 :', lanExposed ? '本机 + Tailscale + 局域网 (0.0.0.0)' : ('本机 + Tailscale (' + bindHosts.join(', ') + ')'));
  console.log(' 访问令牌 : 已加载（指纹 ' + TOKEN_HASH + '，完整令牌见 ~/.claude-remote/config.json）');
  console.log(' 本机地址 : ws://127.0.0.1:' + PORT + '/ws');
  for (const ip of tailscale) console.log(' Tailscale: ws://' + ip + ':' + PORT + '/ws');
  if (lanExposed) {
    for (const ip of lan) console.log(' 局域网   : ws://' + ip + ':' + PORT + '/ws');
  }
  console.log(' 浏览器测试: http://127.0.0.1:' + PORT + '/');
  console.log(' 新会话默认目录:', CWD);
  if (FOLLOW_DESKTOP) console.log(' 生命周期 : 随 Claude 桌面端自动启停');
  console.log('==============================================');
  try { restampPhoneBranches(); } catch (e) { log('启动改标手机分支失败:', e.message); }
  try { reconcileDesktopForkLinks(); } catch {}
  try { reconcileWslDesktopRecords(); } catch {}
  for (const ms of [2500, 6000]) { const t = setTimeout(() => { try { reconcileDesktopForkLinks(); try { reconcileWslDesktopRecords(); } catch {} } catch {} }, ms); if (t.unref) t.unref(); }
  startDesktopWatchdog();
  if (SESSION_ARG) attachSession(SESSION_ARG, false);
}

for (const host of bindHosts) {
  const srv = http.createServer((req, res) => {
    try { handleHttpRequest(req, res); }
    catch (e) { log('HTTP 请求处理异常:', e.message); try { if (!res.headersSent) sendJson(res, 500, { ok: false }); } catch {} }
  });
  srv.on('upgrade', (req, socket, head) => {
    socket.on('error', (e) => log('upgrade socket error:', e.message));
    let url;
    try { url = new URL(req.url || '/', 'http://127.0.0.1'); }
    catch { socket.write('HTTP/1.1 400 Bad Request\r\n\r\n'); socket.destroy(); return; }
    if (url.pathname !== '/ws') { socket.write('HTTP/1.1 404 Not Found\r\n\r\n'); socket.destroy(); return; }
    if (!isUpgradeAllowed(req)) {
      log('拒绝非法 ws upgrade:', req.headers.host || '', req.headers.origin || '', 'from', req.socket.remoteAddress);
      socket.write('HTTP/1.1 403 Forbidden\r\n\r\n'); socket.destroy(); return;
    }
    const remoteIp = req.socket.remoteAddress || 'unknown';
    if (checkAuthRateLimit(remoteIp).blocked || unauthConns >= MAX_UNAUTH_CONNS) {
      socket.write('HTTP/1.1 429 Too Many Requests\r\n\r\n'); socket.destroy(); return;
    }
    log('ws upgrade 请求:', req.url, 'from', remoteIp);
    wss.handleUpgrade(req, socket, head, (ws) => wss.emit('connection', ws, req));
  });
  srv.on('error', (e) => {
    log('监听失败 (' + host + ':' + PORT + '):', e.message);
    if (host === '127.0.0.1' || host === '0.0.0.0') process.exit(1);
    startedCount++;
    if (startedCount >= bindHosts.length) onAllListening();
  });
  httpServers.push(srv);
  srv.listen(PORT, host, () => {
    startedCount++;
    if (startedCount >= bindHosts.length) onAllListening();
  });
}

function shutdown() {
  try { reconcileDesktopForkLinks(); } catch {}
  try { reconcileWslDesktopRecords(); } catch {}
  if (desktopWatchTimer) { clearInterval(desktopWatchTimer); desktopWatchTimer = null; }
  clearInterval(wsHeartbeatTimer);
  releaseHookPendings('桥接服务退出');
  killSideChild();
  killAllChildren();
  try { wss.close(); } catch {}
  for (const srv of httpServers) { try { srv.close(); } catch {} }
  process.exit(0);
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
process.on('uncaughtException', (e) => log('未捕获异常:', e && e.stack ? e.stack : e));
process.on('unhandledRejection', (e) => log('未处理的 Promise 拒绝:', e && e.stack ? e.stack : e));
