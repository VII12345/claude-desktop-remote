# Claude 远程控制（安卓 App + 浏览器 + PC 桥接服务 + 桌面端插件）

用手机（安卓 App 或浏览器）远程查看和操控跑在你电脑上的 Claude Code / Claude 桌面端会话：

- **会话列表与桌面端同步**：左侧抽屉直接按 Claude 桌面端侧栏的分组展示（置顶、各个手动分组、未分组、已归档），会话的标题、置顶、归档、模型、思考强度、Ultracode、WSL 发行版都来自桌面端的数据；支持重命名、置顶、归档、移动到分组、Fork 副本、删除。
- **实时同步**：实时流式输出、**Markdown 渲染**（标题 / 粗体 / 行内代码 / 代码块 / 列表 / 引用 / 表格 / 链接，App 与网页都支持）、连续的工具调用自动合并成一行（点一下展开整组，组内每个工具再点看输入/输出）、在手机上**批准/拒绝**权限请求、回答 `AskUserQuestion`、批准计划、中断、切换审批模式；对桌面端**正在运行**的会话还能**真同步**——手机发的消息直接注入原会话，手机上的审批 / 中断也直接作用于原会话。
- **右侧详情面板**：操作（重命名/置顶/归档/移动分组/Fork/旁聊/删除）、任务（后台子代理 / 工作流 / 后台脚本 / Monitor）、文件浏览器（直接读项目目录与文件）、Git（分支、变更、diff 统计、最近提交）、上下文用量（实时百分比与构成 + 桌面端账本）、**旁聊 Sidechat**（不写入主对话、不带工具，用同一会话的上下文回答）。
- **底部信息胶囊**：项目 · 位置（本地 / WSL · Debian）· 当前分支 · 模型（点开可切模型 / 思考强度 / Ultracode）· 上下文用量百分比。
- **新建对话可选项目**：列出最近的项目（带是否运行、WSL 标记、会话数），点一下填进目录。
- **附件**：输入框左侧「＋」可拍照、选图片（可多选，自动压缩）、选任意文件，图片以 base64 直接作为 image 内容块发给 Claude；聊天记录里的图片附件显示缩略图，点开看大图。
- **斜杠命令自动补全**：输入框以 `/` 开头时弹出命令面板（按前缀过滤，方向键 / Tab / Enter 选择），命令回显在历史里还原成 `/effort high` 这样的一行用户气泡（App 与网页都支持）。
- **8 套 Material 3 主题**：默认「Google 深色」，另有 Google 浅色、Material 青翠、石墨蓝、锌灰、午夜蓝、Claude 暖橙、暖橙浅色（网页端 5 套）；界面带 Material 3 动效（按压反馈、淡入/滑入/弹层动画）与 edge-to-edge 系统栏，适配竖屏手机。
- **桥接服务可装成 Claude Code 插件**（`plugin/`，v0.6.5 自包含：服务端、网页端与 `ws` 依赖都内置在插件里），**随 Claude 桌面端自动启停**（桌面端运行时拉起，桌面端关闭后同步退出），不需要手动开服务；Windows 上 `plugin/install.mjs` 还会注册开机自启监听脚本 `watch-desktop.mjs`（开机或桌面端启动时若桥接没跑就自动拉起）。

```
安卓 App ──WebSocket──▶ 桥接服务 server.js（Windows / Debian / Linux / macOS 均可运行）
                          ├─ 运行中的会话：跟随转录 jsonl 实时镜像 + cc-msg 消息管道注入原会话（真同步）
                          │    + PermissionRequest hook（设置里的 HTTP hook）把桌面端审批/提问/计划确认转发到手机
                          ├─ 续接副本 / 历史会话 / 新会话：claude CLI（stream-json 双向管道），手机全权控制
                          └─ 桌面端数据：会话元数据（标题/置顶/归档/分组/模型/effort）、侧栏分组、用量账本
```

## 截图

> 截图中的真实对话内容（会话标题、消息正文、工具命令、项目路径）已做马赛克打码处理，仅保留界面结构。

| 对话（工具组收成一行 + Markdown） | 工具组展开 / 单个工具展开 | 左侧抽屉（桌面端分组） | 新建对话选项目 |
| --- | --- | --- | --- |
| <img src="docs/screenshots/app-chat.png" width="230"> | <img src="docs/screenshots/app-tool-expanded.png" width="230"> | <img src="docs/screenshots/app-drawer.png" width="230"> | <img src="docs/screenshots/app-new-session.png" width="230"> |

| Markdown · 代码块 | Markdown · 表格与引用 | 模型 / 思考强度 / Ultracode | 设置（胶囊开关） |
| --- | --- | --- | --- |
| <img src="docs/screenshots/app-markdown-code.png" width="230"> | <img src="docs/screenshots/app-markdown-table.png" width="230"> | <img src="docs/screenshots/app-model-menu.png" width="230"> | <img src="docs/screenshots/app-settings.png" width="230"> |

| 右侧面板 · 操作 | 上下文用量 | Git | 文件 |
| --- | --- | --- | --- |
| <img src="docs/screenshots/app-panel-actions.png" width="230"> | <img src="docs/screenshots/app-panel-context.png" width="230"> | <img src="docs/screenshots/app-panel-git.png" width="230"> | <img src="docs/screenshots/app-panel-files.png" width="230"> |

| 旁聊 Sidechat | 附件菜单 | 浅色主题 · 对话 |
| --- | --- | --- |
| <img src="docs/screenshots/app-sidechat.png" width="230"> | <img src="docs/screenshots/app-attach-menu.png" width="230"> | <img src="docs/screenshots/app-settings-light.png" width="230"> |

| 用户消息长按操作（Fork / 回退 / 编辑 / 复制） | 回退后原文填回输入框 | 桌面端运行中 · 模型菜单（点选自动 Fork 并切换） |
| --- | --- | --- |
| <img src="docs/screenshots/app-message-actions.png" width="230"> | <img src="docs/screenshots/app-rewind.png" width="230"> | <img src="docs/screenshots/app-model-menu-readonly.png" width="230"> |

浏览器客户端（同一套功能，同样支持 5 套主题与设置面板）：

| 会话列表（桌面端分组） | 对话（Markdown 渲染 + 工具组） |
| --- | --- |
| <img src="docs/screenshots/web-list.jpg" width="330"> | <img src="docs/screenshots/web-chat.jpg" width="330"> |

## 目录

| 路径 | 说明 |
| --- | --- |
| `plugin/remote-bridge/server/server.js` | 桥接服务（单文件，内置 `public/index.html` 网页端与 `vendor/ws` 依赖；`server/server.js` 只是转发的兼容入口） |
| `plugin/remote-bridge/server/public/index.html` | 浏览器客户端（同一服务同时提供，功能与 App 对齐） |
| `plugin/remote-bridge/` | 自包含的 Claude Code 插件（`SessionStart` hook 自动启停桥接服务，并幂等注册 PermissionRequest hook） |
| `server/deploy/claude-remote.service` | Debian/Ubuntu 上的 systemd 服务示例 |
| `plugin/` | Claude Code 插件市场（marketplace + `remote-bridge` 插件）与安装脚本 `plugin/install.mjs` |
| `android/` | 安卓源码（Kotlin + 原生 View + OkHttp，无 AndroidX 依赖） |
| `docs/screenshots/` | 上面的截图 |

## 下载（GitHub Releases）

[Releases](https://github.com/VII12345/claude-remote-control/releases) 页面提供两个资产：

- `ClaudeRemote-demo.apk` — 安卓 App（debug 签名，Android 8.0+，仅用于试用；APK 不入库，只放在 Release 资产里）。
- `ClaudeRemote-bridge-v0.6.5.zip` — 自包含插件包：`plugin/remote-bridge/` 内置桥接服务、网页端与 `ws` 依赖（无需 `npm install`），外加 `server/` 兼容入口与安装脚本。解压后在该目录运行 `node plugin/install.mjs --port 8787 --token 123456` 即可（见下文「桌面端插件」）。

仓库是公开的，直接下载 Release 资产即可。

## 界面与功能（安卓 App / 浏览器）

### 会话列表与左侧抽屉

- 会话按**桌面端侧栏分组**排列：`运行中` → `置顶` → 各手动分组（名字与顺序来自桌面端 `claude_desktop_config.json` 的 `dframe-code-sections` / `dframe-group-scopes`）→ `未分组` → `已归档`（默认折叠，列表右上角归档图标可切换显示）。
- **顶部「运行中」分组**：正在活的（`live` 且未归档）会话单独聚合在最上方，空闲绿点、busy 蓝点（网页端带脉冲动画），组内 busy 排前；它与「置顶」/手动分组并列出现（同一会话照旧留在原分组），只作快捷入口。没有其他分组时不在它后面画分隔线。首屏目录骨架阶段就带这个分组（服务端 `session_dirs` 下发 `running`，`busy` 字段与完整列表的 `status` 同口径）。
- **首屏目录骨架**：打开 App / 页面先即时渲染目录名（服务端 `session_dirs` 只读分组元数据、不扫 `.jsonl` 转录），秒进之后后台再拉完整 `sessions` 填进各目录；首次打开若有正在运行的会话（`running_session_id`），两端都直接自动进入它，没有就停在列表。`list_sessions {staged: true}` 先回 `session_dirs` 再回 `sessions`。
- **会话搜索**：列表与抽屉顶部各有搜索框，按会话名 / 项目 / cwd / 环境标签过滤（安卓 `listFilter` / `drawerFilter`，网页 `listFilter` / `drawerFilter`）；搜索时自动带出已归档会话，没命中显示「没有匹配的会话」。
- **组内按 `savedEnvironment` 分桶**（跟随桌面端 `sessions_group_by`）：服务端给每个会话下发 `folder_group`（`folder_key` / `folder_name` / `folder_kind` / `folder_wsl`）——桌面端记录带 `startedFromEnvironmentId`（或 cwd 命中已保存环境预设 `ccd-session-presets.json`）的归入「已保存环境」桶（标签 = 预设名）；其余按 git 仓库根目录归入文件夹桶（家目录显示 `~`，`scratch-workspaces` 等无目录会话归 `This computer`）。安卓与网页端在「未分组」段内按这个桶再分组，与桌面端侧栏一致。
- **Fork 父子嵌套**：父行左侧有展开箭头（有 Fork 子行时才出现），子行缩进显示在父行下面（安卓每层 22dp），与桌面端侧栏一致；链式 Fork 按桌面端规则命名 `X (fork)` → `X (fork 2)` → `X (fork 3)`，同一父会话下兄弟不重名。嵌套关系来自服务端下发的 `forked_from`（手机 Fork 分支取 `branches.json` 的 `from` / `resumeSid`，桌面端原生 Fork 记录取 `forkedFromSessionId` / `spawnedFromSid`，`local_` 记录解析到它当前的 cli id）。手机 Fork 分支经 `claude://resume` 导入桌面端后，服务端会给桌面端记录补写 `forkedFromSessionId` 与同款「父标题 (fork)」标题（去掉 `titleSource`，与桌面端原生 Fork 记录同形）；巡检在 watchdog tick 与退出前会重试（桌面端只在启动时读会话记录），桌面端下次启动后这条分支同样嵌在父会话下。
- 列表/抽屉里的分组标题可点击折叠；每行显示会话名、项目、思考强度、相对时间、运行状态、`WSL · Debian` 等环境标签。抽屉（对话记录）默认全部折叠，只展开「运行中」。
- 每行的「⋯」菜单：**重命名**（写进转录的 `custom-title` 并覆盖显示名）、**置顶/取消置顶**、**归档/取消归档**、**移动到分组**、**Fork 副本**（在手机/网页续接）、**删除会话**（只在本服务的 `~/.claude-remote/overrides.json` 里记为删除，不改桌面端文件）。
- 对话页左上角菜单按钮打开抽屉，底部「＋ 新建对话」与列表/设置入口。

### 对话页

- 顶部：返回抽屉、标题、`环境 · 目录 · 模型 effort` 副标题、连接状态点、右侧「⋯」打开详情面板。
- 消息区：用户气泡（带附件标签）、思考过程、助手正文、工具调用行、每轮用时与 token（`输入 X / 输出 Y / 缓存读 Z`，替代原来的费用显示；桌面端会话在转录里一轮有多条 assistant 行且同一 `message.id` 拆成多行并重复带 usage，服务端按回合 + `message.id` 去重累加，每个 id 取最新 usage，`end_turn` 时汇总进 `turn_end`，口径与子进程 `result.usage` 的整轮用量一致）。
- **对话完成提醒**：任意正在运行的会话（桌面端 / 终端 / 手机子进程）从 busy 转为 idle 或退出时，服务端向在线客户端广播 `session_completed {session_id, name, project, is_error, at}`（5 秒去重、不落历史；已归档 / 已删除的会话不推）。安卓发系统通知（`POST_NOTIFICATIONS` 运行时申请，点击通知带 `pendingOpenSid` 直达该对话；发送失败时保留待打开目标，等重连 `hello` 后再补发 attach），网页端在设置面板里「对话完成提醒」开关控制（页面在后台时弹浏览器通知，开关时申请权限、被拒给出提示）。
- **活动状态行（思考中 / 正在跑的工具 + 已用时）**：对话底部、输入框上方显示当前正在做的事——左侧 3 个橙色圆点依次脉冲（错开 140ms 循环明暗动画），中间是状态文字，右侧是**本轮已用时**（从本轮用户消息起算、跨步骤累加，和桌面端一致：`52s`、`57s`、`1m 46s`），末尾一个折叠箭头；空闲 / 回合结束 / 切走会话时自动消失。工具标签和桌面端一样转成进行时（`Read rest of …` → `Reading rest of …`，`Connect … and check …` → `Connecting … and checking …`），超过 72 字符按桌面端样式截断成 `… con...`；工具跑完后保持这个工具标签，直到下一步思考真正开始流式输出（约 TTFT 1.3s 后）才切到 `Thinking`。桌面端由转录里的 `call-started` 行给出工具的真实开始时间与描述（无描述时用 `工具名 · 参数摘要`），手机侧定时用本地时钟续算。
- **计划表（桌面端 pinned task list）**：只读镜像 / 真同步桌面端会话时，安卓与网页在输入框上方显示桌面端那张计划表——标题是 `update_plan` 的 `intro`，下面是步骤清单与完成进度（`4/5`）；已完成显示 ✓、进行中显示脉冲点（加粗）、待办显示虚线空心圆，点标题栏可折叠。计划状态由服务端从转录里的 `mcp__ccd_turn__update_plan` / `mcp__ccd_turn__wrap_up` 调用与成功结果按桌面端 handler 的同一套规则重放得到（`items` 整体替换，最多 12 条；`done` / `start` 用 1 起始序号；`advance` 勾掉当前 `in_progress` 并开始下一个 `pending`；数字非法或 `items` 为空等失败调用不改状态——`items` 非法时桌面端会先清空计划，这里同样清空；裸 `Plan updated.` 表示桌面端进程已丢失计划状态，也清空）；`wrap_up` 成功（桌面端「把清单勾掉」）或一轮正常结束（转录里 `stop_reason: end_turn`，桌面端把进行中的那一步勾掉）时，待办/进行中的步骤在显示上记为已完成，下次 `update_plan` 更新时回到真实状态。实时变化广播 `plan` 事件（`{type:"plan", active, intro, steps:[{content,status}]}`，不进历史回放），新附着 / 断线续接时随 `attached.plan` 下发当前计划（无计划时 `active:false`）；手机自己的子进程会话没有桌面端的 `ccd_turn` 工具，不会出现计划表。
- **连续工具调用合并成一行**：中间没有正文隔开的一串工具调用（比如一次回复里连跑 30 个 Bash/Edit）收成一个折叠组，只占一行——`N 次工具调用  Bash ×34 · Edit ×6 …`（有失败的调用会标红 `✗ N 处出错`）。点一下展开整组、看到组内每个工具一行；再点某个工具看它的「输入」「输出」（错误输出标红）。设置里「工具调用默认展开」打开后，组内工具默认展开输入/输出。只有单个工具时直接显示那一行，不套组。
- **Markdown 渲染**：助手正文按 Markdown 显示——`#` 标题（分级放大加粗）、`**粗体**`、`*斜体*`、`~~删除线~~`、`` `行内代码` ``（等宽 + 底色）、``` 围栏代码块 ```（整行宽底色带、等宽、圆角）、有序/无序/任务列表（`- [ ]` / `- [x]`）、`>` 引用、`---` 分隔线、`|` 表格（表头加粗）、`[文字](url)` 链接（http(s) 用浏览器打开，本地路径点击复制到剪贴板）、裸 URL 自动识别。流式输出时实时渲染（节流重绘，回合结束再补一次完整渲染）。旁聊回答同样渲染。**表格与围栏代码块**在安卓端渲染成独立卡片：表格工具栏支持「横版（网格横滑）/ 竖版（每行一张键值卡片，4 列及以上默认竖版）」一键切换、全屏查看（可旋转横屏）、复制 Markdown；代码块卡片带语言标识与一键复制、内部横向滚动。网页端表格同样支持横版/竖版切换与复制。
- 底部输入区：输入框（多行自适应）、`＋` 附件菜单、审批模式下拉（`default / auto / acceptEdits / plan / dontAsk / bypassPermissions`）、中断按钮、发送按钮。
- **回到底部 / 新消息按钮**：消息区右下角悬浮按钮。用户停在底部时新消息继续自动跟随滚底；往上翻看历史时不抢滚动，只在按钮上高亮「新消息 ↓」，点一下滚回底部。安卓与网页端同一规则。
- **斜杠命令自动补全（`/`）**：输入框内容以 `/` 开头且还在输命令名（`/` + 字母数字及 `_:.-`，还没输入参数）时，输入框上方弹出命令面板——按前缀过滤、最多 12 项，每项显示命令名与中文说明（如 `/effort` → 调整思考强度），方向键上下选择，`Tab` / `Enter` / 点击填入 `/命令名 ` 并留在输入框等参数。命令表由服务端在 `attached` / `session` 里下发（`slash_commands` / `slash_enabled`）：手机子进程会话（续接副本 / Fork / 新会话）用 CLI `init` 每轮上报的真实命令表（`slash_commands` + `terminal_slash_commands`），没上报时退回内置常用命令表；真同步（可输入）下仍显示面板，但标注「斜杠命令不会在原会话执行」，只读镜像 / 等待态不显示面板。历史里的命令回显（转录中的 `<command-name>` / `<command-args>`）还原成 `/effort high` 这样一行用户气泡。
- 输入框下方 **chips**：`项目`（打开文件面板）、`位置`（本地 / WSL · Debian，打开操作面板）、`分支`（打开 Git 面板）、`模型 effort`（弹出模型/思考强度/Ultracode 菜单）、`上下文 N%`（打开上下文面板）。上下文为实时值时显示 `N%`，估算值时带 `≈`。
- **续接副本**条默认隐藏：只读镜像 / 真同步时不再占用输入框上方，可在 **设置 → 对话显示 → 显示「续接副本」条** 打开；Fork 入口在「⋯」面板与行菜单里。
- **用户消息长按操作（Fork / 回退 / 编辑 / 复制）**：长按任意用户气泡弹出底部面板（网页端为悬停快捷按钮 + 右键 / 长按菜单）：
  - **从此处 Fork**：保留这条消息之前的上下文（到上一条完整回复结束为止），用 `claude --resume <会话> --resume-session-at <切点> --fork-session --session-id <新 id>` 派生出一个**独立的新对话**（Claude 自己的 fork 语义）：新对话由手机/网页控制，以一条单独的 `… (Fork)` 会话出现在列表里；**原对话完全不受影响、不隐藏、不修改**，两个对话各走各的，可随时在列表里切回原对话（原对话若还在运行，切回去会重新附着为真同步/只读镜像）。
  - **回退到这里**：回到这条消息之前（这条消息及之后都不进入新分支），并把原消息原文填回输入框，下一条消息写入新分支。
  - **编辑并发送**：弹出编辑框（预填原文），修改后从这条消息处派生新分支并立即发送修改后的内容。
  - **复制**：复制全文到剪贴板。
  - 每一轮的切点按 CLI 的 `--resume-session-at` 语义解析：沿 `parentUuid` 向上找最近的 `stop_reason: end_turn` 助手回复；第一条消息之前没有可回退内容（「回退」会提示改用编辑）。**Fork 不会隐藏原对话**；只有**回退 / 编辑**（它们是在原对话的位置上"改写后继续"，同一个会话位置只该有一个后继）才会把被取代的旧**手机**分支从列表隐藏（记在 `overrides.json` 的 `superseded_by`，转录文件仍在磁盘，可恢复显示）；桌面端原会话和转录完全不动。
  - 真同步 / 只读镜像会话上做这些操作 = 在**手机端**分出一个新的手机分支并接管（原会话不受影响，仍留在列表里可随时切回）；在手机自己的分支上操作则是在该分支上继续派生（Fork 同样保留旧分支）。
- **桌面端 Rewind 同步**：桌面端点「Rewind to here」后 CLI 会换新的 cli 会话 id 并起新进程（`hostSessionId` 不变，记录里写 `priorCliSessionIds` / `rewindEdges` / `pendingRewindTo`）。桥接服务轮询注册表时发现旧进程/旧 cli id 失效 → 按同一 `hostSessionId` 找到新的运行中会话并自动重新附着、广播新的 `attached` + `history`；若新 CLI 还没起（桌面端要等发下一条消息），记录里的 `cliSessionId` 仍停在旧值，新 cli id 只在 `rewindEdges.child` 上 —— 手机端此时点开这条会话（无论点旧 id 还是回退末端的新 id）进入**只读等待态** `waiting`：历史按 `rewindEdges.forkPoint` 裁成回退后的样子、提示「等待桌面端继续…」，不会拉起手机自己的子进程（避免消息写进桌面端看不到的手机分支）；桌面端一发出下一条消息（新 CLI + 转录出现）就自动切到真同步/只读镜像并续上。等待期间桌面端再次 Rewind 会重新按新切点裁剪；也可以在等待态直接「Fork 副本」从切点派生手机分支。桌面端在运行中的进程里原地 Rewind（转录被截断重写）时也会检测文件变小并重建历史。旧 cli id 仍留在列表里时点开会自动跳到该桌面会话回退链末端的 cli 会话（`currentCliOf` 沿 `rewindEdges` 走到底）。
- **子进程环境隔离**：桥接服务常由桌面端 `SessionStart` hook 拉起，进程环境里带着桌面 CLI 自己的 `CLAUDECODE`、`CLAUDE_PID`、`CLAUDE_EFFORT`、`CLAUDE_CODE_*`（`CLAUDE_CODE_ENTRYPOINT=claude-desktop-3p`、`CLAUDE_CODE_HOST_SESSION_ID`、`CLAUDE_CODE_MESSAGING_SOCKET/TOKEN` 等）。`buildChildEnv()` 在合并 `~/.claude/settings.json` 的 `env` 块之前先清掉这些变量（与 WSL 启动器的做法一致），否则本服务拉起的 `claude -p` 子进程会被 CLI 当成桌面端自己的会话登记（`entrypoint=claude-desktop-3p`），会话列表归属和镜像判断都会认错。清掉之后再显式设 `CLAUDE_CODE_ENTRYPOINT=terminal`（见下一条）。
- **手机发起的会话与桌面端侧栏**：桌面端 Code 侧栏的 CLI 会话列表（`listCliSessions`）有两层条件：
  - **转录入口标记**：`sdk-cli`（`-p` 子进程的默认标记）和 `claude-desktop-3p`（从桌面端转录 fork 出来会继承的标记）会被过滤，`terminal` 不在隐藏表里。桥接服务拉起的子进程（Windows 的 `buildChildEnv()`、WSL 启动器及其 `--settings` 叠加文件）统一把 `CLAUDE_CODE_ENTRYPOINT` 设为 `terminal`（普通终端 CLI 入口；实测 Windows CLI 2.1.347 和 WSL CLI 2.1.358 都会把新转录标成 `terminal`），新会话、续接、Fork/回退/编辑分支落盘后转录里的入口标记都是 `terminal`。旧版本留下的手机分支转录（`sdk-cli` 或 `claude-desktop-3p` + `entrypointInherited`）由 `restampPhoneBranches()` 在桥接服务启动时改写成 `terminal` 并删掉 `entrypointInherited`（保留原修改时间；归桌面端记录所有的 cli id、手机端已删除 / 已被取代的分支、正在运行的会话不动；幂等）；`attachSession()` 续接旧分支前也会先改标一次（同样受归属 / 删除 / 取代 / 运行中保护）。支持该特性的桌面端里，CLI 会话列表只收 48 小时内活跃（或正在运行）的转录。
  - **桌面端自身的功能开关（决定侧栏到底列不列 CLI 行）**：主进程把 `listCliSessions` 包在 `_c()` 后面，`_c()` = GrowthBook 特性 `1985233154`（`index.chunk-jp38q589.js` 的 `pt(n)` 包装在开关关闭时直接返回 `[]`）。本机桌面端是 3P 自定义部署（`deploymentMode: 3p`，gateway 提供方），没有 GrowthBook bootstrap URL，主进程用的是编译进包的**静态特性表**（`growthBookSource()` 返回 `{kind:"static"}`）：实际加载 176 个特性（= 72 个 forced + 104 个 remote 带值，见 `index.chunk-hir5insl.js` 的 `mts` / `_ts` / `yts`），与 `main.log` 每次启动的 `[growthbook] loaded 176 features` 完全吻合；`1985233154` 不在静态表里 → `Qhn("1985233154")` 为 false → **这种 3P 部署下主进程的 `listCliSessions` 永远返回空，桌面端 Code 侧栏不会出现任何 CLI 会话行（`terminal` 转录也一样，不只是手机分支）**。这个开关查的是编译进桌面端的静态表，没有可改的配置项（本版 `YXt()` 对 `CLAUDE_DEV_FORCE_GATES` 环境变量覆盖实现为 `return new Set`，是空操作）；渲染层查询还另有会话标记等条件（`zG`），但 `_c()` 已经是硬阻塞。
  - 所以 `terminal` 改标是必要的（在支持 `1985233154` 的桌面端 / 官方部署上 CLI 行会列出；桌面端主进程的恢复扫描、`/resume` 选择器和导入也都认这些转录），但在本机 3P 部署里**不会**让手机分支以侧栏 CLI 行出现。2026-12-26 在真实桌面端 UI 上核实：手机新建会话 `32099cbf-938b-454c-9fe9-b890fcfd3d20` 于 20:47:51 发出第一条消息、转录全部行 `entrypoint:"terminal"`；桌面端主进程 20:48:57 的恢复扫描把它算进 `3 recoverable`（215 条扫描）；但 20:57–21:50 桌面端侧栏始终没有任何 CLI 行，「This computer」里只有桌面端自己存的 3 条 `local_` 记录，各分组下也没有手机分支。
  - 在本机桌面端看到手机会话的可行路径（都走没被 `_c()` 包的功能开关）：桌面端「This computer」里用 `/resume` 选择器（`listResumableCliSessions`，未包 `_c()`）挑中手机会话导入 / 续接；或打开深链 `claude://resume?session=<uuid>`（主进程 `claudeURLHandler` 的 `case Dd.Resume` → `importCliSession`，新建一条引用该 CLI 转录的桌面端 `local_` 会话记录，会出现在侧栏）；「Import N Claude Code sessions」提示（`probeImportableCliSessions` / `importAllCliSessions`，未包 `_c()`）走同一导入路径——本机 localStorage 的 `code-importable-cli-sessions` 已是 `"2"`。导入只新建桌面端 `local_` 记录，转录仍是手机分支那份（手机端看到的是桌面端记录、只读镜像）；这些路径在 3P 部署下未逐个在 UI 上点过（3P 下 OS 深链入口状态报 `app_third_party` 不可用，但 `claude:` 协议在 Windows 上仍注册）。
  - 没发过消息的新分支（还没写转录，如刚 `new_session` 就关掉）在上面任何路径里都还看不到，发出第一条消息、转录落盘后才行；WSL 里归桌面端记录所有的手机分支（如 `60d9faf2`）由桌面端自己的记录行显示，不需要改标。

### 附件上传

- `＋` → **拍照**（系统相机，`IMAGE_CAPTURE`）、**选择图片**（相册多选，自动缩放到 ≤1568px、JPEG 84%）、**选择文件**（任意类型，≤8MB）。一次最多 8 个附件。
- 图片在子进程会话里以 `{type:"image", source:{type:"base64", ...}}` 内容块直接发给 Claude（模型能直接看图）；在真同步会话里图片与文件会保存到磁盘（Windows：`~/.claude-remote/uploads/<会话>/`；WSL：`/tmp/claude-remote-uploads/`），并把保存路径作为说明注入原会话。
- 浏览器端同样支持 `＋` 菜单 / 粘贴图片，读取为 base64 发送。

### 右侧详情面板（「⋯」）

| 标签 | 内容 |
| --- | --- |
| **操作** | 会话信息（项目 / 位置 / 目录 / 模型 / Ultracode / 模式 / 分组）+ 重命名、置顶、归档、移动到分组、Fork 副本、旁聊、删除 |
| **任务** | 后台任务（子代理 / 工作流 / 后台脚本 / Monitor）：类型图标、标题、状态徽章（运行中脉冲 / 完成 / 失败 / 已停止）、实时与总耗时、detail（命令 / 描述）、note（结果摘要）与任务 ID；数据来自服务端 `bg_tasks` 状态机和 `attached.bg_tasks` |
| **文件** | 浏览会话工作目录（含 WSL 路径），点文件直接读取内容（≤512KB 文本），带「上一级」与刷新 |
| **Git** | 当前分支、ahead/behind、变更文件（带状态徽标）、`diff --stat`、最近提交 |
| **上下文** | 实时/估算用量百分比、进度条、构成分类（System prompt / System tools / MCP / Skills / Messages / Autocompact buffer 等，来自 CLI `get_context_usage`），以及桌面端用量账本（累计花费、轮数、输入/输出/缓存读、工具调用计数） |
| **旁聊** | 见下 |

### 旁聊 Sidechat

问一个**不影响主对话**的小问题：不写入对话记录、不带工具、由同一会话的上下文回答，可连续追问。

- 子进程会话（Fork / 历史 / 新会话）：通过 CLI 控制协议 `side_question` 直接问，主对话可以同时在跑。
- 只读镜像 / 真同步会话：桥接服务在第一次旁聊时起一个**常驻的旁聊子进程**——`claude -p --input-format stream-json --output-format stream-json --no-session-persistence --resume <id> --fork-session`（复制一份会话上下文作答，不写任何转录文件）。之后每次追问都发给同一个进程（`control_request` 的 `side_question`，附上之前的问答作为 history），所以是接续的同一段旁聊，不再每问一次起一个新进程；旁聊子进程与主对话的桌面端进程完全独立，主对话在跑也不影响。手机全部断开 / 切换会话 / 停止镜像时子进程被回收，下次旁聊重新起。
- 多轮旁聊会带上之前的问答作为 history；回答在面板里**就地更新**（只改那一条的答文字，不重建输入框），主对话刷新时旁聊输入框不丢焦点、不丢已输入的文字和光标。
- 面板右上角 **「＋ 新对话」**：清空本地旁聊历史并通知服务端回收常驻旁聊子进程（`sidechat_new`，不动主会话/主 child）；之后的问题带 `fresh: true` 发出，服务端起一个**空白旁聊子进程**（不带 `--resume/--fork-session`，不继承主会话上下文、不写转录、不带工具），只靠客户端随问题带上的 history 在这轮新对话里连续追问。切换会话 / 重新 attach 别的会话时自动回到默认模式（继承主会话上下文）。网页端同样有「＋ 新对话」按钮。

### 模型 / 思考强度 / Ultracode

- 点「模型」chip 打开菜单：模型列表（别名 · 显示名 · 描述，读取桌面端 `settings.json` 的 `ANTHROPIC_DEFAULT_*_MODEL*`；多个别名映射到同一个上游模型时用 `Fable / Opus / Sonnet / Haiku` 前缀区分）、思考强度 `Low / Medium / High / Extra / Max`、Ultracode 开关。
- 子进程会话（`can_change_model / can_change_effort` 为 true）：走 CLI 控制协议 `set_model` 与 `apply_flag_settings {effortLevel, ultracode}`，即时生效。
- 只读镜像 / 真同步：模型、思考强度与 Ultracode 由桌面端原会话进程持有——桥接服务只能看它的转录、经 cc-msg 管道注入用户消息（管道没有改模型 / effort / Ultracode 的控制帧），桌面端也是在自己进程内用控制请求改的，所以这些选项**无法在原会话上直接改**。菜单里选项仍然可点：点任意模型 / 思考强度 / Ultracode 会弹出确认「切换为「…」」，点「Fork 并切换」（网页端为确认后 `fork_session {session_id, model?, effort?, ultracode?}`）即从当前进度派生一个手机副本并直接应用新配置，桌面端原会话不受影响，首轮对话后自动同步到桌面端侧栏。`attached` 事件里 `can_change_model` / `can_change_effort` / `can_toggle_ultracode` 只在 `child` 模式为 true。在手机自己的子进程分支上，`set_model`、`apply_flag_settings {effortLevel, ultracode}` 即时生效（实测：改 effort 后下一次 api-request 的 effort 变为新值，改 model 后助手模型随之改变；子进程 stdin 的 `/effort high`、`/model claude-sonnet-5` 也有效）。

### 新建对话

「＋ 新建对话」弹出对话框：工作目录输入框 + **最近的项目**列表（来自桌面端与历史转录的 cwd 聚合，显示项目名、短路径、是否运行中、WSL 标记、会话数），点项目即填入目录；「开始」后以桌面端默认模型 / 思考强度 / effort 启动新的 CLI 子进程会话。

### 主题与动画

- **安卓 8 套 Material 3 主题**，默认 **Google 深色**（Material Design 3 Tonal Blue Dark）：**Google 深色**、**Google 浅色**、**Material 青翠**（Sage）、**石墨蓝**、**锌灰**、**午夜蓝**、**Claude 暖橙**、**暖橙浅色**。颜色走 `colors.xml` 令牌，状态栏/导航栏、气泡、卡片、抽屉、弹层跟着变。网页端 5 套：石墨蓝（默认）、锌灰、午夜蓝、Claude 暖橙、浅色。
- **动画**：Material 3 动效曲线（emphasized decel/accel、standard、overshoot），按钮按压缩放反馈；新消息淡入上浮、活动状态行 3 点脉冲 + 已用时逐秒跳动、抽屉从左侧滑入、右侧面板从右侧滑入、弹层弹入/缩放淡出（底部抽屉向下滑出）、状态点脉冲；工具组展开淡入、收起淡出（正在收起的工具组会先淡出再隐藏）；回放大量历史时临时禁用动画。
- **Edge-to-edge**：Android 11+ 用 `WindowInsets`（systemBars + displayCutout + ime）给内容加安全区留白，状态栏/导航栏透明且随主题切换深浅色图标；Android 8–10 回退到旧版着色系统栏。
- 开启 `largeHeap`，WebSocket 大帧在后台线程用 `JsonReader` 流式解析（超大帧有降级路径），折叠的工具行/思考正文延迟 inflate。

## 会话类型与手机上的能力

| 会话 | 手机上点开后的行为 | 手机能力 |
| --- | --- | --- |
| **正在运行**（Claude 桌面端 / 终端里的交互式会话） | **真同步**：实时跟随转录文件；输入框里发的消息通过该会话的消息管道（cc-msg）注入原会话；审批 / 提问 / 计划确认通过 PermissionRequest hook 转发到手机；中断走管道的 `priority:"now"` 帧；原会话的思考和回复也会流回手机。 | 发送消息（含附件）、审批、回答提问、批准计划、中断、切换审批模式（见下）；Fork 副本在「⋯」面板。 |
| 运行中的会话找不到消息管道或令牌 | 退化为**只读镜像**：桌面端里发生的一切手机都能看到，输入框禁用。 | 只读；Fork 副本在「⋯」面板（设置里可打开「续接副本」条）。 |
- **Fork 副本**（`--resume <id> --fork-session`） | 从桌面端会话派生的独立副本，桌面端原会话完全不受影响。 | 发送、审批、问答、计划批准、中断、切换模式、切模型/强度/Ultracode、旁聊（全功能）。 |
| **Fork 行**（从用户消息「从此处 Fork」派生） | 从切点处复制上下文的新独立对话（`claude --resume <源> --resume-session-at <切点> --fork-session --session-id <新 id>`），原对话不受影响、仍在列表里。 | 同 Fork 副本：全功能（含切模型/强度/Ultracode）。 |
| **历史会话**（`~/.claude/projects` 里已关闭的转录） | 直接 `claude --resume <id>` 续接。 | 全功能。 |
| **等待桌面端**（桌面端点「Rewind to here」后还没发下一条消息） | 桌面端记录里 `rewindEdges` 的 `parent→child` 已经写入，但 `cliSessionId` 还停在旧值、新 CLI 还没起。手机端打开这条会话进入**只读等待态**（`attached.mode = "waiting"`）：历史按 `rewindEdges.forkPoint` 裁到回退后的位置，输入框禁用；轮询发现桌面端发下一条消息（新 CLI + 新转录）后**自动切到真同步/只读镜像**。也可以点「Fork 副本」或长按消息 Fork / 回退 / 编辑，从回退切点派生一个**手机控制的新分支**（该分支不会同步回桌面端）。 | 只读等待；Fork / 回退 / 编辑（派生手机分支）；旁聊（基于切点之前的上下文）。 |
| **手机新建 / 手机控制中** | 桥接服务自己拉起的 `claude` CLI 子进程。切走会话时子进程**停放**（`parkedCtxs` 快照）继续跑完，不中断正在进行的回合；后台期间的事件只写它自己的转录、不推给正在看别的会话的客户端，切回时直接接着看（不重拉进程）；空闲 15 分钟自动回收，删除会话连带结束后台子进程。 | 全功能；后台会话等待审批时列表行带「待审批」标记，进入该会话即可审批。 |

### 桌面端数据同步

桥接服务直接读取桌面端的数据文件（只读，不改写）：

- **会话元数据**：`%LOCALAPPDATA%/Claude-3p/claude-code-sessions/<账号>/<工作区>/local_<uuid>.json`（Linux/macOS 对应 `local-agent-mode-sessions` 目录）里的 `title / titleSource / isStarred / isArchived / model / effort / sessionSettings.ultracode / permissionMode / wslConfig.distro / cwd / lastActivityAt` 等。
- **侧栏分组**：`claude_desktop_config.json` → `preferences.epitaxyPrefs['dframe-code-sections']`、`['dframe-group-scopes']`、`['dframe-local-slice'].pinnedOrder`。
- **用量账本**：`local-agent-mode-sessions/<账号>/.../usage-ledger/*.ndjson`（最近 14 天），按会话聚合花费、轮数、token、工具调用次数。
- 本服务自己的修改（重命名 / 置顶 / 归档 / 移动分组 / 删除）存在 `~/.claude-remote/overrides.json`；重命名还会往转录末尾追加一行 `custom-title`，桌面端也能看到新名字。

### 真同步是怎么做到的

- **看**：桌面端把每个会话的每一步都追加到 `~/.claude/projects/<目录>/<sessionId>.jsonl`，桥接服务每 250ms 读新增的行并转换成事件广播；会话的忙/闲、改名从 `~/.claude/sessions/<pid>.json` 注册表轮询；权限模式从转录里用户行的 `permissionMode` 字段跟踪。
- **写（消息）**：每个交互式 Claude 会话会在本机监听一个会话间消息管道（Windows 是命名管道 `\\.\pipe\LOCAL\cc-msg-<hex>`，Linux/macOS 是 Unix socket 文件），路径登记在注册表 json 的 `messagingSocketPath`，认证令牌在该 pid 的伴生 `.key` 文件里。桥接服务连接管道，先发一行 `{"type":"auth","token":...}`，再发 `{"type":"user","message":{...}}` 把手机的消息注入正在运行的会话。令牌只在服务端内存里使用，**不会下发到手机**。原会话把这条消息记成一条 `queued_command` attachment（origin 为 `peer`），桥接服务把它还原成对话里的用户气泡。
- **审批 / 提问 / 计划**：Claude Code 的 `PermissionRequest` hook 在每次要弹权限确认（工具授权、`AskUserQuestion`、`ExitPlanMode`）时先执行。安装脚本往用户设置 `~/.claude/settings.json` 的 `hooks.PermissionRequest` 里追加一条 HTTP hook：`http://127.0.0.1:8787/hook/permission`。桌面端会话要弹审批时，CLI 先把 hook 输入 POST 到这里 → 桥接服务转成手机上的审批卡片 → 手机回答后，桥接服务把 hook 决策 JSON（`hookSpecificOutput.decision`：`allow` + `updatedInput`/`updatedPermissions`，或 `deny`）作为 HTTP 响应回给 CLI。
  - 必须是**设置里的 hook**：Claude Code 在 auto 模式下不信任插件 / 技能 / 子代理自带的 hook 批准，但「设置里的 hook 可以回答大部分提示」。
  - 不接管的情况一律返回 `{}`（不做决策）：手机没连、hook 的 `session_id` 不是当前真同步的那个会话（比如桥接服务自己拉起的子进程、别的桌面会话）、等待手机超时（默认 5 分钟）——CLI 会照常弹出桌面端原生审批框。手机也可以点卡片上的「桌面端处理」主动把这次审批交还桌面端。
  - 手机端点击「允许 / 始终允许 / 拒绝 / 提交回答 / 批准并执行」分别对应 hook 决策的 `allow`（`updatedInput` 带上 AskUserQuestion 的 `answers`；「始终允许」带上 `permission_suggestions` 作为 `updatedPermissions`；批准 `ExitPlanMode` 时附加 `setMode: acceptEdits`）与 `deny`。
- **中断**：管道接受带顶层 `priority:"now"` 的 user 帧——CLI 会立即中止正在生成的回合（结果为 `error_during_execution`），随后把这条消息作为 peer 消息送达并开启一个短回合。桥接服务发的文本是明确的停止指令（“请立即停止当前任务…只回复一句‘已停止’”），所以原会话会立刻停下并只回一句“已停止”。若此时正有一张等待手机的 hook 审批卡片，则改为回 `deny` + `interrupt:true`，直接结束这一轮。
- **切换审批模式**：运行中的原会话的权限模式只存在于桌面端进程里，管道（cc-msg）只能注入用户消息、没有改模式的控制帧。所以真同步下手机选的新模式先记为「待生效」：在下一次手机端批准（hook allow）时，桥接服务把 `updatedPermissions: [{type:"setMode", mode, destination:"session"}]` 附在 hook 决策里下发给 CLI；CLI 接受后转录里下一轮用户行会带上新的 `permissionMode`，手机标签随之更新。手机端会明确提示「待生效」，不会把标签提前显示成已切换；若桌面端拒绝（尤其是 `bypassPermissions`），到桌面端切换或 Fork 副本在手机子进程里直接切。**副本 / 历史续接 / 新会话**（本服务拉起的 CLI 子进程）走 stdio 控制协议 `set_permission_mode`，六种模式（默认审批 `default` / 自动判断 `auto` / 接受编辑 `acceptEdits` / 计划模式 `plan` / 不询问 `dontAsk` / 绕过权限 `bypassPermissions`）都能即时切换；子进程启动时带 `--allow-dangerously-skip-permissions`，否则 CLI 会拒绝切到 `bypassPermissions`。
- 如果管道不可用（会话不是交互式、令牌读不到、连接失败），发送时会收到提示，可改用 Fork 副本。

## 桌面端插件（随桌面端启动自动运行）

`plugin/` 是一个标准的 Claude Code 插件市场：`plugin/.claude-plugin/marketplace.json` + 自包含插件 `remote-bridge`（`plugin/remote-bridge/`，v0.6.5）。插件内置桥接服务 `plugin/remote-bridge/server/server.js`（连同网页端与纯 JS `ws` 依赖都在插件目录里）、`SessionStart` hook 的 `scripts/ensure-server.mjs`，以及幂等注册 PermissionRequest hook 的逻辑。每次 Claude 桌面端 / CLI 开新会话时 `ensure-server.mjs` 运行：

- 首次运行自动初始化 `~/.claude-remote/config.json` 并往 `~/.claude/settings.json`（及运行中的 WSL）幂等注册 PermissionRequest HTTP hook；
- 默认 `followDesktop: true`：只在检测到 Claude 桌面端在运行时才拉起桥接服务（`--follow-desktop`），桌面端关闭后服务同步退出；
- 服务已在跑且脚本路径/修改时间没变就立即退出；插件更新后（脚本路径或 mtime 变了）在空闲时经本机 `POST /shutdown` 热重启到新版。

所以**不用手动开服务**，打开桌面端会话即自动启动桥接。`server/server.js` 只是转发到插件内置服务的兼容入口。

安装（一次即可，Windows / Linux / macOS 通用，需要 Node 18+ 和 `claude` CLI 在 PATH 里）。在仓库里直接跑：

```powershell
node plugin/install.mjs --port 8787 --token 123456
```

或者从 [Releases](https://github.com/VII12345/claude-remote-control/releases) 下载 `ClaudeRemote-bridge-v0.6.5.zip`，解压后进入解压目录运行同一条命令（包内是自包含插件，不需要 `npm install`）。

安装脚本做四件事（都是幂等的）：

1. 写配置 `~/.claude-remote/config.json`（`port` / `token` / `cwd` / `followDesktop`，`--no-follow-desktop` 可关掉随桌面端启停）；
2. `claude plugin marketplace add plugin/` + `claude plugin install remote-bridge@remote-bridge -y`（在 `~/.claude/settings.json` 的 `enabledPlugins` 里启用插件）；
3. 往 `~/.claude/settings.json` 的 `hooks.PermissionRequest` 里追加/更新我们自己的那条 HTTP hook `http://127.0.0.1:<port>/hook/permission`（timeout 600）。**只增删自己的那一条**（按 URL 匹配），已有的其它 hook（比如 Clawd on Desk 的 `127.0.0.1:23333/permission`）原样保留；改之前会把原设置备份为 `settings.json.bak-claude-remote-<时间>`。Windows 上如果检测到正在运行的 WSL 发行版，会对其中每个用户的 `~/.claude/settings.json` 做同样的幂等合并（`--no-wsl` 跳过）；WSL 设置文件里的 `env` 等其它字段不动，备份收紧为 600；
4. Windows 上把桌面端启动监听脚本 `watch-desktop.mjs` 拷到 `~/.claude-remote/`，并在开机启动目录写一个无弹窗的 `claude-remote-watch.vbs`（`--no-autostart` 跳过，`followDesktop: false` 时不注册；`--uninstall` 会移除）：开机或 Claude 桌面端启动后，每 3 秒检查一次，桥接服务没在跑就调 `ensure-server.mjs` 拉起，配合 `--follow-desktop` 桌面端关闭后服务自动退出。

卸载：`node plugin/install.mjs --uninstall`（移除 hook 并卸载插件，配置保留）。

- 改完设置后，**正在运行的旧会话**可能还是旧 hook 配置；Claude Code 会动态读取设置里的 hooks，实测在当前桌面会话里新加的 hook 立刻生效；若没生效，新开一个桌面端会话即可。
- 插件自带的 SessionStart hook 只在**新会话启动**时触发；桌面端已经开着会话但桥接没跑时，再开一个新会话（或手动 `node server/server.js`）即可。
- Linux 上如果 `node` 不在桌面端进程的 PATH 里，插件 hook 的 `command: "node"` 可能找不到；可改用安装脚本写进设置里的等价命令（绝对路径）或把 node 加进 PATH。

## 第一步（备选）：手动启动桥接服务

需要 Node.js 18+。服务端已完全内置在 `plugin/remote-bridge/server/`（含 `vendor/ws` 依赖与网页端），不需要先 `npm install`；`server/server.js` 只是转发到它的兼容入口。

启动（默认就是多会话模式，不需要任何模式参数）：

```powershell
node server/server.js --port 8787 --token 123456
```

启动后会打印本机/局域网地址、令牌和新会话默认目录。PC 上先用浏览器打开 `http://127.0.0.1:8787/` 填令牌点连接确认，再试手机。

### 在 Debian / Ubuntu / 其他 Linux 上运行

同一份 `server.js` 可直接在 Linux 上运行，没有 Windows 专有依赖：

```bash
# 1) 安装 Node 20（NodeSource 或 nvm 均可）
curl -fsSL https://deb.nodesource.com/setup_20.x | sudo -E bash - && sudo apt-get install -y nodejs

# 2) 拷贝项目（不需要 npm install，ws 依赖已内置）
sudo mkdir -p /opt/claude-remote && sudo cp -r server plugin /opt/claude-remote/

# 3) 用运行 claude 的那个用户启动（必须能读到该用户的 ~/.claude）
node /opt/claude-remote/server/server.js --port 8787 --token 123456 --cwd /home/<user>/projects
```

也可以用插件自动启动（同 Windows）：

```bash
cd /opt/claude-remote && node plugin/install.mjs --port 8787 --token 123456
```

- **claude 可执行文件**：服务会先在 `PATH` 和 `~/.local/bin`、`/usr/local/bin`、`/usr/bin`、`~/.npm-global/bin` 里找 `claude`；找不到就用 `--claude /完整/路径/claude` 或环境变量 `CLAUDE_BIN` 指定。
- **API 环境**：和 Windows 一样，服务读取运行用户的 `~/.claude/settings.json` 的 `env` 块（`ANTHROPIC_BASE_URL` / `ANTHROPIC_AUTH_TOKEN` 等）传给子进程；令牌只在服务器上。
- **会话**：Linux 上 Claude Code 的注册表、转录目录、消息管道（Unix socket）结构与 Windows 相同，`~/.claude/sessions/<pid>.json` 的 `messagingSocketPath` 是 socket 文件路径，Node 的 `net.connect(path)` 对命名管道和 Unix socket 通用，所以真同步直接可用。
- **防火墙**：`sudo ufw allow 8787/tcp`（或只允许 Tailscale/WireGuard 网段）。
- **常驻**：`server/deploy/claude-remote.service` 是 systemd 单元示例——改好 `User`、`WorkingDirectory`、`--token`、`--cwd` 后 `sudo cp` 到 `/etc/systemd/system/`，`systemctl enable --now claude-remote`，`journalctl -u claude-remote -f` 看日志。

App 里可以直接填 Debian 主机的地址 `ws://<Debian的IP>:8787/ws`；连过一次的主机会被记住，之后在 **设置 → 主机** 里点一下即可在本机（Windows）和 Debian 之间切换。

### WSL（Debian 等）里的 Claude 会话

桥接服务跑在 Windows 上时，会自动把**正在运行的 WSL 发行版**里的会话也列出来（不需要在 WSL 里另起服务）：

- **发现**：通过 `\\wsl.localhost\<发行版>\home\<用户>\.claude` 读取 WSL 里的 `sessions/` 注册表与 `projects/` 转录；进程存活看 `\\wsl.localhost\<发行版>\proc\<pid>` 是否存在。列表里 WSL 的会话会带一个 `WSL · Debian` 小标签（App、网页、会话标题下都会显示）。
- **真同步**：转录直接从 UNC 路径增量读取；发消息 / 中断时，Windows 的 Node 连不上 Linux 的 Unix socket，服务会把一小段中继脚本写到 WSL 的 `/tmp/claude-remote-wsl-relay.mjs`，用 `wsl.exe -d <发行版> -u <用户> -- node /tmp/...` 连上原会话的 cc-msg 管道发帧。令牌只经本机 stdin 传给中继，不出现在命令行里。
- **续接 / 副本 / 新建**：选 WSL 的历史会话（或在「新建会话」里选 WSL 项目 / 填 Linux 路径如 `/home/<user>/project`）时，服务用 `wsl.exe -d <发行版> -u <用户> --cd <Linux目录> -- node /tmp/claude-remote-wsl-launch.mjs <WSL 里的 claude> ...` 启动子进程：启动器先读 WSL 自己的 `~/.claude/settings.json` 的 `env` 块（API 网关 / 令牌 / 模型映射），再探测 Windows 桌面端 settings.json 的网关是否可达——可达（镜像网络下 WSL 能直连 Windows 的本地网关）就与桌面端一致地用它覆盖：合并进进程环境，并把这份 env 写成 600 权限的 `/tmp/claude-remote-wsl-settings.json` 通过 `--settings` 传给 claude（CLI 启动时会用自己读到的用户设置覆盖进程环境，所以只设进程环境不够）；不可达则保留 WSL 自己的 env。优先使用桌面端自带的 `~/.claude/remote/ccd-cli/` 最新版二进制。
- **审批 hook**：安装脚本会把 PermissionRequest hook 同时写进 Windows 和 WSL 各用户（`--no-wsl` 可跳过）的 `~/.claude/settings.json`——只增删自己的那一条，其它字段（`env`、`sandbox`、`permissions`、别人的 hook）原样保留；每个文件先备份，WSL 里的备份会收紧为 600 权限。WSL 里正在运行的会话需要重启一次才会加载新 hook（新开的会话直接生效）。
- **前提**：WSL 发行版处于运行状态（有进程在跑）；`wsl.exe` 可用；WSL 里有 `node`（Debian 自带或 `apt install nodejs`）。`/health` 里的 `wslHookInstalled` / `wslRoots` 可确认 hook 与根目录发现情况。

### 命令行参数

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--port` | `8787` | 监听端口 |
| `--cwd` | 当前目录 | 手机新建会话时的默认工作目录 |
| `--token` | 随机 6 位 | 手机端连接令牌 |
| `--model` | 桌面端默认模型 | 手机新建/续接会话时传给 `claude --model`；不传则续接沿用原会话的模型 |
| `--permission-mode` | `default` | 手机侧子进程的默认权限模式（`default`/`auto`/`acceptEdits`/`plan`/`dontAsk`/`bypassPermissions`） |
| `--session` | 不指定 | 启动后自动打开某个会话（把活动会话通过 `/ws` 共享给所有已连接设备） |
| `--claude` | `claude` | claude 可执行文件路径（不在 PATH 时用） |
| `--hook-wait` | `300000` | 真同步 hook 审批等待手机回答的最长时间（毫秒）；超时后把审批交还桌面端原生弹窗 |

### WebSocket 协议速查

客户端 → 服务端：`auth {token, resume_sid?, resume_epoch?, last_seq?, resume_fp?, reconnect?, screen?}`、`list_sessions {staged?}`、`list_projects`、`attach_session {session_id, fork?, resume_sid?, resume_epoch?, last_seq?, resume_fp?}`、`load_history {before_seq, before_fp?, limit}`、`fork_session`、`new_session {cwd, model, effort, ultracode, permission_mode, name}`、`user_message {text, attachments?}`、`get_attachment {id}`、`message_action {op: fork|rewind|edit, message_id, text?}`、`permission_response`、`permission_release`、`interrupt`、`set_permission_mode`、`set_model`、`set_effort`、`set_ultracode`、`get_context_usage`、`get_git {cwd?}`、`list_files {path}`、`read_file {path}`、`sidechat_ask {request_id, question, history}`、`rename_session`、`pin_session`、`archive_session`、`move_session {session_id, group_id}`、`delete_session`、`ping`。

服务端 → 客户端：`hello {cwd, default_cwd, active, busy, mode, platform, models, efforts, default_effort, default_model}`、`session_dirs {dirs, active, running_session_id, sections, groups, sessions_group_by}`（dirs 项带 `key / name / icon / accent? / running? / busy?`）、`sessions {items, active, sections, groups, sessions_group_by}`（item 带 `forked_from`、`folder_key / folder_name / folder_kind / folder_wsl`、`live / status`、`waiting_perm`）、`session_completed {session_id, name, project, is_error, at}`、`attach_failed`、`plan {active, intro, steps:[{content,status}]}`、`bg_tasks {active, tasks:[{id, kind, title, status, started_at, ended_at?, detail?, note?}]}`、`projects {items}`、`attached {…, can_change_model, can_change_effort, can_toggle_ultracode, slash_commands, slash_enabled, epoch?, last_seq?, resume?, has_delta?, fp?, anchor_seq?, plan?, bg_tasks?}`、`history {items, epoch, last_seq, has_more, before_seq, remaining, fp}`、`history_delta {session_id, epoch, items, last_seq, fp}`、`history_more {session_id, items, has_more, before_seq, remaining, by_fp?}`、`session`、`status`、`user {text, msg_id?, attachments?}`（附件的 `kind=image` 项只带 `{id, name, kind, mime}`，位图数据不随事件下发）、`attachment_data {id, data?, ok, mime}`、`prefill {text}`、`delta {kind, text, start_seq?, chunk?, fp?}`、`tool_use {id, name, summary, input}`、`tool_result {tool_use_id, is_error, preview, truncated, full}`、`permission_request`、`permission_resolved`、`turn_end {…, context_used, context_window, input_tokens?, output_tokens?, cache_read_tokens?, cache_write_tokens?}`、`context_usage`、`git`、`files`、`file`、`sidechat_reply`、`activity {active, kind: thinking|text|tool, label, since, elapsed_ms}`、`notice`（后台会话的 `permission_request` 带 `session_id` + `background: true`，提醒用户切到该会话处理）。

**断线重连的增量续接（epoch + seq）**：服务端给每个转录维护 `epoch`（服务启动 id + 转录代号，`clearTranscript()` 换会话时递增）和事件 `seq`。客户端在 `auth` / `attach_session` 里带 `resume_sid` / `resume_epoch` / `last_seq`：`sid` 与服务端当前活动会话一致、`epoch` 相同、`last_seq` 不旧于 transcript 里最早的事件、且差量不超过历史页上限（220 条 / 1 MB）时，服务端回 `attached {resume: true, has_delta, last_seq}`（有差量时紧跟一条 `history_delta`），只补发错过的事件；任何一条不满足（服务重启、换过会话、差量太大、客户端没带游标）就退回全量 `attached {resume: false}` + `history`。重连时 `auth.reconnect = true` + `screen` 告诉服务端客户端之前在哪个界面：非对话页（列表 / 设置）重连不会被服务端的活动会话强行拉回对话；对话页且服务端活动会话就是本机正在看的会话时，`auth` 阶段直接续接，不再重复发 `attach_session`。

**手机本地历史缓存（内容指纹 `fp` + `resume_fp`）**：每条事件写入转录时，服务端对「历史回放也会重现」的语义事件（`user` / `delta` / `tool_use` / `tool_result` / `turn_end`）算一条链式指纹 `_f = sha1(上一条._f + 归一化签名)`，并把尾部指纹以 `fp` 字段随 `attached` / `history` / `history_delta` / `delta` 下发。安卓端把每个会话已同步的历史事件 + `fp` 存到本机 `filesDir/chatcache/<sid>.json`，再次打开该会话时先直接用本地缓存铺出画面（不等网络），再带 `resume_fp` 请求：与当前尾部指纹相同 → 服务端只回 `attached {resume: true, has_delta: false}`（不下发历史）；能在历史链里定位到中间位置且差量在上限内 → 只补发之后的 `history_delta`；定位不到（桌面端回退/重写/截断）→ 退回整页 `history`。指纹只含内容不看 `seq`，所以跨服务端重启、跨会话切换都有效；服务端重启后 `seq` 会重排，命中时 `attached` 附带 `anchor_seq`（命中的那条事件在当前转录里的编号），客户端据此把本地缓存的 seq 轴重挂到新编号上；翻页 `load_history` 带 `before_fp`（缓存最早一条的指纹）优先按内容定位页边界，定位不到再退回 `before_seq`。流式 `delta` 带 `start_seq`/`chunk` 标记，客户端据此把分片合并成回放格式的累积全文存进缓存。

**图片附件按需取回**：`user` 事件只带元信息 `{id, name, kind, mime}`（`id` 为内容 SHA-1，位图存服务端 `~/.claude-remote/attachments/`）；安卓/网页端先在气泡里放缩略图占位，发 `get_attachment {id}` 取回 `attachment_data` 后再显示，点缩略图可看大图。回放桌面端转录时同样从 `image` 内容块还原附件元信息。

## 第二步：安卓端连接

1. 把 Releases 里的 `ClaudeRemote-demo.apk` 装到手机（Android 8.0+）。竖屏手机和平板都适配（横竖屏切换会重排界面）。
2. 手机和 PC 连同一个 Wi-Fi（或 Tailscale），打开 App，填服务启动时打印的**局域网地址** `ws://<PC的IP>:8787/ws` 和令牌，点“连接”。连过的主机会记住并显示在连接页的「已保存的主机」列表里，点一下直接连；默认停在连接页让你选主机，在设置里打开「启动时自动连接上次主机」后，再次打开 App 会直接连上次成功的主机。
3. 进入**会话列表**：按桌面端分组展示；左上角菜单打开同一份会话抽屉，右上角是归档显示开关、刷新、新建对话（＋）与设置（⚙）。
4. 对话页：见上面「界面与功能」。
5. 权限审批卡片（真同步走 hook，副本/历史/新会话走 stdin 控制协议，卡片样式相同）：
   - 普通工具：`允许` / `始终允许`（把本次 `permission_suggestions` 一并交给 CLI，后续同类操作不再询问）/ `拒绝`；真同步时多一个 `桌面端处理`（把这次审批交还桌面端原生弹窗）
   - `AskUserQuestion`：多问题用标签页切换，逐题点选选项或填写“其他回答”，再「提交回答」
   - `ExitPlanMode`：展示计划全文，`批准并开始执行` 后自动切到 `acceptEdits`
6. 断线后 App 自动重连（0.5s 起、最长 2s 间隔），并自动回到原来的会话；重连走**增量续接**：在 `auth` / `attach_session` 里带 `resume_sid` / `resume_epoch` / `last_seq`，服务端 `epoch` 一致且差量在上限内时只补发 `history_delta`（错过的事件），否则退回全量 `attached` + `history`；同会话全量重载时先保留当前画面，等新 `history` 到达时再一次性替换（网络抖动不白屏），重连期间也不重复清空已有的 git / 上下文 chips。
7. **本地历史缓存**：看过的会话历史（含内容指纹 `fp`）自动存在手机本机 `filesDir/chatcache/` 下；再次打开该会话时先用本地缓存直接铺出画面（不等网络），同时带 `resume_fp` 向服务端续传：内容没变则不下发任何历史，有新内容只补 `history_delta`，指纹对不上（桌面端回退/重写）才回退整页 `history`。

### 设置界面（列表右上角 / 抽屉底部 ⚙）

| 分组 | 设置项 |
| --- | --- |
| **外观 · 主题** | 安卓 8 套 Material 3 主题磁贴（实时预览 + 即时切换，保存在本机）：**Google 深色**（默认）、**Google 浅色**、**Material 青翠**、**石墨蓝**、**锌灰**、**午夜蓝**、**Claude 暖橙**、**暖橙浅色**。状态栏/导航栏、输入框、气泡、卡片、按钮全部跟着变。 |
| **对话显示** | **显示思考过程**：`完整` / `折叠` / `隐藏`；**工具调用默认展开**（默认关闭：连续的工具调用合并收成一行，点一下展开整组；组内每个工具再点看输入/输出）；**显示工具结果摘要**；**显示每轮用时与 token**（回复结束时显示本轮耗时与输入/输出/缓存读 token）；**显示「续接副本」条**（默认关闭）。开关是胶囊样式（48×24dp，圆形滑块，带滑动动画）。 |
| **主机** | 当前连接地址与服务端平台（Windows / Linux / macOS）、已保存主机列表（连过的自动记住，点按切换，🗑 删除），用于在 Windows 本机和 Debian 主机之间切换；**启动时自动连接上次主机**开关（默认关闭，先选主机）；已连接时提供「断开连接并返回主机选择页」。 |
| **关于** | 版本与真同步/副本的行为说明。 |

### 连不上时

- Windows 防火墙可能拦了 8787 端口：在弹窗里允许 Node.js，或手动放行入站 TCP 8787。
- 模拟器（如 MuMu）里 App 的流量可能到不了宿主机局域网，用 ADB 反向转发：`adb reverse tcp:8787 tcp:8787`，App 里填 `ws://127.0.0.1:8787/ws`（MuMu 实测用这个已跑通）。
- 不放心明文走局域网的话，用 Tailscale/ZeroTier 组一个私有网络，填 Tailscale 的 IP 即可。

## 已验证的行为（MuMu 模拟器 / Android 12 实测 + 浏览器实测）

- **会话列表/抽屉**：与桌面端分组一致（置顶、若干手动分组、未分组、已归档）；行内显示项目、effort、时间、运行状态、`WSL · Debian` 标签。
- **左侧抽屉**：滑入动画、分组折叠、会话「⋯」菜单（重命名 / 置顶 / 归档 / 移动到分组 / Fork / 删除）、底部新建对话与设置入口。
- **右侧面板**：操作（重命名 → 转录追加 `custom-title` 并广播 `session`）、文件（列目录 / 读文件）、Git（本仓库：`feat/desktop-sync`、27 个变更、diffstat、最近提交）、上下文（子进程会话 6% 实时值 31.1K/500K + 4 个构成分类；只读/真同步显示估算值）、旁聊（App 与网页都实测得到回复）。
- **底部 chips**：项目 / 位置 / 分支 / 模型 effort / 上下文百分比；模型菜单（Fable/Opus/Sonnet/Haiku 前缀区分 + 思考强度分段 + Ultracode 开关）；`set_effort high`、`set_model claude-haiku-5-5` 在子进程里即时生效并收到 notice。
- **新建对话选项目**：列出最近项目（运行中 / WSL 标记 / 会话数），点选后 `new_session` 启动子进程。
- **附件**：网页端上传 1×1 红色 PNG → 模型回答“红”；App 端 `＋` 菜单（拍照 / 选择图片 / 选择文件）与附件预览条；用户气泡里的附件标签与完整文字（修掉了带附件时气泡被压窄裁剪的问题）。
- **工具调用分组**：连续工具调用合并成一行（`45 次工具调用 ccd_turn/update_plan ×1 · Bash ×34 · Write ×1 · Edit ×6 · Read ×3 ✗ 2 处出错`），点击展开整组为逐行工具；再点单个工具显示「输入」「输出」，再点收起；网页端同样（`.tgroup` / `.ghead`）。
- **Markdown 渲染**：App 端 `Markdown.kt`（Spannable：`RelativeSizeSpan`/`EmphasisSpan`/`TypefaceSpan("monospace")`/`BackgroundColorSpan`/`LineBackgroundSpan` 画代码块底色带/`ClickableSpan` 链接），网页端 `mdToHtml()`（先 `esc()` 再套标签，链接只放行 http(s)/mailto，本地路径渲染为不可点 span）。实测 App 的标题、粗体、行内代码、代码块、有序/无序/嵌套列表、引用、分隔线、表格、链接都正常；网页端同样。
- **设置开关**：胶囊形（轨道 48×24dp 圆角、18dp 圆形滑块、开启时强调色 + 滑块滑到右侧），浅色与深色主题都检查过。
- **主题**：Google 深色（默认）/ Google 浅色 / Material 青翠 / 石墨蓝 / 锌灰 / 午夜蓝 / Claude 暖橙 / 暖橙浅色全部可用；设置里切主题后整套界面重建并重新 attach 回原会话（实测深色聊天、抽屉、面板、设置页截图）。
- **真同步**：点开正在运行的桌面端会话 → `attached.mode = "live"`、`writable = true`、`can_interrupt = true`、`can_set_mode = true`；手机上发消息 → 管道注入原会话 → 原会话的思考/工具/回复实时镜像回手机；服务重启后 App 自动重连并回到该会话。
- **真同步 · 审批（hook）**：用真实 `claude` CLI 进程（带 cc-msg 管道、登记进 `~/.claude/sessions`）跑一个要写文件的回合；桥接服务 attach 后，CLI 的 `PermissionRequest` hook 把请求 POST 到 `/hook/permission` → 模拟器上的 App 弹出真实的审批卡片 → 点「允许」→ hook 返回 `allow` 决策 → 文件写出、回合正常结束。手机不在线 / 非当前会话 / 超时一律返回 `{}`，不干预桌面端。
- **真同步 · 中断**：正在生成 2500 字文章时经桥接发 `interrupt` → 管道收到 `priority:"now"` 帧 → 当前回合立即结束，原会话只回一句“已停止”，之后状态回到空闲。正在等待手机的 hook 审批时中断则回 `deny + interrupt`，直接结束该轮。
- **Fork 副本**：派生副本（新 sessionId），手机发消息、写文件审批「始终允许」→ 文件落盘、回合结束。
- 历史会话续接（`--resume`）：发消息得到回复；审批卡片 → 允许后文件写出；拒绝后文件不创建、Claude 如实回复未执行。
- 新建会话：`new_session` → 发送 → 流式输出 → 回合结束。
- 审批重发：服务端断线/重连后 `attached.pending` 会带上未决请求，新设备也能接着审批。
- 多个客户端（手机 + 浏览器）同时连上，都收到 `attached` / `history` 与后续广播。
- 只读镜像（找不到管道时）：回放历史 + 实时状态，发送被拦截并提示。
- **用户消息 Fork / 回退 / 编辑**（桥接端 WS 脚本 + 模拟器 App 实测，使用独立 lab 会话，不碰真实会话）：
  - Fork 第 2 条消息 → 新 `session_id`、历史只剩第 1 条（切点为上一轮 `end_turn` 回复）；在新分支发消息得到回复。
  - 回退到第 2 条消息之前 → 历史只剩第 1 条，`prefill` 把原文填回 App 输入框（截图确认）；再发送后回复写入新分支。
  - 编辑第 2 条消息 → 自动发送改写后的文本并得到回复，旧文本不在历史里。
  - 对自己的分支再次回退 → 用新分支已写出的转录定位成功；旧分支从会话列表隐藏，只剩新分支；被取代的旧分支 id 记在 `overrides.json` 的 `superseded_by`。
  - 回退 / Fork 到第一条消息：回退会提示没有可回退内容；Fork 从开头开始。
- **真同步下切换模型 / 思考强度 / Ultracode**：`attached` 为 `live` 时 `can_change_model = false`、`can_change_effort = false`、`can_toggle_ultracode = false`，菜单项仍可点 —— 点击弹出确认「切换为「…」」，点「Fork 并切换」即 `fork_session {session_id, model|effort|ultracode}` 派生出应用新配置的手机副本；服务端收到后广播「已 Fork 手机副本并应用：…（首轮对话后自动同步到桌面端侧栏）」。网页端同样确认后派生。子进程会话里点菜单则直接 `set_model` / `set_effort` / `set_ultracode` 生效。
- **历史分页（防 OOM）**：`history` 只发最近 220 条事件 / 1 MB（`has_more`、`before_seq`、`remaining`），顶部有「加载更早的对话（还有 N 条）」按钮，点它发 `load_history {before_seq, limit}` 收 `history_more`；页面首尽量不把 `tool_result` 与对应 `tool_use` 切在两页。安卓端 `largeHeap` + 后台线程解析大帧 + 折叠内容延迟 inflate + 回放时禁用动画，网页端同步支持「加载更早的对话」。
- **真同步 / 只读会话上的一键 Fork 并切换**：模型、思考强度、Ultracode 菜单在 `live` / 只读下不置灰，点选后确认「Fork 并切换」→ `fork_session` 携带新配置派生手机副本，原会话不受影响；`bypassPermissions` 的桌面端会话发消息时输入框与提示会说明消息会被扣留（held），建议切模式或 Fork 副本。
- **手机分支自动同步到桌面端**：手机新建 / Fork / 回退 / 编辑产生的分支首轮对话落盘后，若本机 Claude 桌面端正在运行，服务端自动用官方深链 `claude://resume?session=<uuid>` 触发桌面端 `importCliSession` 导入到桌面端侧栏（Windows 用 `cmd /c start`，macOS 用 `open`）；也可在 App / 网页的「⋯」面板点「同步到桌面端侧栏」（`import_to_desktop`）手动重试。
- **插件自包含 + 随桌面端启停（v0.6.0）**：`plugin/remote-bridge/server/` 内置服务端、网页端与 `vendor/ws`，安装无需 `npm install` / 外部仓库；`ensure-server.mjs` 自动初始化配置、幂等注册 PermissionRequest hook，`followDesktop: true` 时只在 Claude 桌面端运行时拉起 `server.js --follow-desktop`（桌面端关闭后服务同步退出），脚本路径或 mtime 变化时在空闲窗口经 `POST /shutdown` 热重启到新版；`/health` 返回 `followDesktop`、`scriptPath`、`scriptMtime`。
- **插件安装**：`node plugin/install.mjs` → 插件 `remote-bridge@remote-bridge` 已启用、`~/.claude/settings.json` 里新增我们的 PermissionRequest hook 且保留 Clawd 的 23333 条目、配置写入 `~/.claude-remote/config.json`。
- **活动状态行**（WS 脚本 + 模拟器截图实测）：真同步会话里截图看到 3 个橙色圆点 + 工具真实描述（`Wait for history render and screenshot again`）+ 跳动的 `8s` / `3s` / `5s` 与末尾箭头；回放历史结束后状态行随工具调用实时切换，回合结束消失。JSON 协议里 `activity {active, kind, label, since, elapsed_ms}` 与 `{active:false}` 经 `ws-verify-lab.mjs` 核对。
- **活动状态行对齐桌面端**（`actprobe.mjs` + 模拟器截图实测）：真同步会话里描述转成进行时并截断（`Check …` → `Checking …`、`Inspect …` → `Inspecting …`、`Connecting adb to MuMu emulator and checking server log for phone con...`），工具结束后保持工具标签、`api-request` 后约 1.3s 才切 `Thinking`，已用时从本轮用户消息起累加（模拟器截图 `Capturing emulator chat … 106m 57s`，与桌面端 `52s / 57s / 1m 46s` 同一口径）；带图的 `queued_command` 用户消息也还原成气泡并重置起点。
- **上下文上限读设置**（`ctxprobe.mjs` + 模拟器截图实测）：`/autocompact 400000` 后，只读镜像/真同步的估算值返回 `223.4K / 400.0K · auto-compact: settings`（此前是硬编码的 500K）。
- **旁聊「＋ 新对话」**（`sideprobe.mjs` + 模拟器实测）：默认旁聊继承主会话上下文（问项目目录答 `claude-remotecontrol`）；点「＋ 新对话」后起空白子进程，不带 history 问之前的问题答「没有记录」，带 history 追问仍答对（`OK` → `42`）；`sidechat_new` 回收子进程并回 `sidechat_new_ok`。
- **旁聊接续 + 输入框焦点**（模拟器实测）：打开右面板「旁聊」，在真同步会话上问 “what does this project do in one sentence” → 得到基于本会话上下文的回答；追问 “and who wrote it” → 回答正确指到本会话（用户 + Claude Code、`feat/desktop-sync` 分支），证明两问是同一段接续对话。回答到达、主对话同时持续更新（工具组计数在变）时 `uiautomator` 显示旁聊 `EditText focused="true"` 且已输入的文字仍在，输入框没有失焦。之前 WS 脚本（`ws-verify-lab.mjs`）也核对过 3 连问上下文正确且不写转录。
- **完整历史回放**（模拟器截图 + `fork-semantics-lab.mjs`）：当前长会话点开会看到本轮之前的更早用户气泡（`[Request interrupted by user]`、`/model`、`/autocompact`、`继续吧` 等），一直往上滚都是历史轮次，底部活动状态行仍在。
- **Fork 语义**（`fork-semantics-lab.mjs` 实测）：在真同步会话的某条用户消息处 Fork → 会话列表里同时出现原会话（`owner: desktop, live: true`）与新的 `… (Fork)`（`owner: remote, live: true`，新 session id，子进程 `can_change_model/can_change_effort = true`）；原会话未被隐藏、未改名、转录不变；切回原会话重新附着为真同步；再点 Fork 行按同一 id `--resume` 重新附着（历史 590 条事件）；删除 Fork 行只移除该行；两次测试的 Fork 行都已删除，桥接恢复附着原会话。
- **模型 / 思考强度 / Ultracode 实测**：真同步下原会话不能从手机直接改（原因见上），点菜单项会走一键 `fork_session` 派生并应用新配置；在手机子进程里 `set_model claude-opus-5` / `apply_flag_settings {effortLevel:'max'}` 后下一次 api-request 的 `model` / `effort` 确实变为新值（`ctl-lab3.mjs`）。
- **手机分支的入口标记**（`entry-probe.mjs` / `fork-probe.mjs` / `wsl-entry-probe.sh` 实测入口标记 + `remote-work/vis-repro.mjs` 端到端脚本，合成 HOME/LOCALAPPDATA）：Windows CLI 2.1.347 与 WSL CLI 2.1.358 在 `CLAUDE_CODE_ENTRYPOINT=terminal` 下新转录首条消息带 `entrypoint:"terminal"`（`cli` 会被 CLI 拒绝并退回 `sdk-cli`；`claude-vscode` / `claude-code` 也可用）；从桌面端转录 `--fork-session` 出来的子转录所有行都带新标记而不是继承 `claude-desktop-3p`。按解出的桌面端规则复现：`sdk-cli` / `claude-desktop-3p+inherited` 转录被 CLI 列表的入口过滤挡住，`terminal` 通过；合成桥接服务启动时把旧手机分支（`sdk-cli`、`3p+inherited`）改标成 `terminal` 且保留 mtime，归桌面端记录所有 / 已删除 / 已被取代的分支不动，拉起子进程的环境为 `CLAUDE_CODE_ENTRYPOINT=terminal` 且不含桌面端插件变量，`attach` 旧分支前也改标。
- **手机分支在本机桌面端不显示的原因（真桌面端数据 + chunk 核对）**：本机桌面端是 3P 自定义部署，主进程 `listCliSessions` 被 GrowthBook 特性 `1985233154` 的门控包住，而 3P 部署的静态特性表只有 176 个特性（72 forced + 104 remote，与 `main.log` 启动时的 `[growthbook] loaded 176 features` 一致）、不含 `1985233154`，所以 `_c()` 为 false、`listCliSessions` 恒返回 `[]`，侧栏永远不列 CLI 行；手机会话 `32099cbf` 的转录（20:47:51 写出第一条消息、全部 `terminal`）被桌面端主进程恢复扫描认成可导入（20:48:57 `3 recoverable`/215 扫描），但侧栏 20:57–21:50 无任何 CLI 行。桌面端未开远程调试端口，UI 行状态来自桌面端窗口截图与 localStorage/LevelDB、`~/.claude/sessions` 注册表和主进程日志；`/resume` 选择器 / `claude://resume?session=` 深链 / Import 提示三条导入路径只核对了 chunk 与状态，未在真实桌面端 UI 上逐个点过。

## 已知限制

- 活动会话是**全局单例**：同一时刻所有设备看同一个会话（谁最后 attach 就跟谁），没有按用户隔离；令牌是单用户共享令牌，无 TLS（仅适合本机/局域网/私有网络试用）。
- **真同步的能力边界**：
  - 审批依赖用户设置里的 `PermissionRequest` hook（`plugin/install.mjs` 安装）。没装 hook、或桌面端会话启动时没加载到它，原会话的审批就只在桌面端弹出（手机端看不到）；此时用 Fork 副本。
  - `crossSessionInbound` 为 hold/refuse 时，经管道注入的消息可能被扣住或拒绝，此时原会话不会收到。
  - 中断是先立即中止当前回合、再让原会话接收一条“停止指令”消息（因此对话里会多一句“已停止”，不会继续原任务）；`priority:"now"` 不是纯粹的“无消息中断”。
  - 真同步下切换审批模式是「待生效」：新模式在**下一次手机端批准的审批**里随 hook 决策的 `updatedPermissions(setMode)` 下发给原会话；如果一直不出现审批，模式不会变。`bypassPermissions` 这类放宽权限的切换可能被桌面端拒绝，需要到桌面端确认或改用 Fork 副本。子进程会话的模式切换是即时的。
  - 真同步 / 只读镜像下不能直接改原会话的模型、思考强度、Ultracode（跟随桌面端）；菜单里点选会改为**一键 Fork 副本并应用新配置**（`fork_session`，原会话不受影响）；附件里的图片在真同步下只能存到磁盘给路径，不能作为 image 块注入原会话。
  - 真同步 / 只读会话上的 Fork / 回退 / 编辑是**在手机端分出新分支**（`child` 子进程，`--resume <桌面会话> --resume-session-at <切点> --fork-session`），不会改写桌面端原会话，也不会同步回桌面端；桌面端原会话不受影响，可随时从列表切回。
  - 每条消息的切点沿转录的 `parentUuid` 链解析：压缩（compact）之前的消息、已被后续分支取代的消息、或还没写进转录的消息无法定位（会提示「请稍后再试」）；助手消息里的压缩摘要行被跳过，因此压缩后的会话只能定位压缩边界之后的用户消息。
  - 子进程 `-p stream-json` 模式在第一条用户消息发出前不写转录、不发 `system/init`：刚派生、还没发消息的分支的 `session_id` 由桥接服务用 `--session-id` 预先分配，此时再对这条分支做 Fork / 回退会用来源转录定位。
  - 子进程分支正在生成回复时不能立刻再 Fork / 回退 / 编辑（需等本轮结束或先停止）。
  - 桌面端原会话如果正在运行一个很长的工具调用（如长命令），中断只能中止模型生成，不能强杀正在执行的工具。
  - WSL 里的会话：需要 WSL 处于运行状态且 `wsl.exe` / `node` 可用；WSL 会话要重启一次才会加载新装的 PermissionRequest hook（否则审批只在桌面端弹出，手机端仍可看和发消息）；WSL 里如果只有某些用户装了 hook，以会话所属用户为准。
- 只读镜像（找不到管道）不解析桌面端正在等待的权限气泡；需要手机审批请用真同步（需 hook）或 Fork 副本。
- **斜杠命令**只在手机拉起的子进程会话（续接副本 / Fork / 新会话）里执行：cc-msg 管道只能注入普通用户消息，真同步下输入 `/` 仍会弹出补全面板作参考，但 `/compact`、`/model` 等命令不会在原会话里执行（要改模型 / 强度请用「Fork 并切换」或到桌面端操作）；只读镜像 / 等待态不弹出面板。
- **桌面端 Rewind 同步**：桥接服务通过轮询 `~/.claude/sessions/<pid>.json`、桌面端会话记录（`priorCliSessionIds` / `rewindEdges` / `pendingRewindTo`）以及转录文件大小变化来发现桌面端回退并重新附着/裁剪历史。这套逻辑写了并做了单元级的路径检查（`desktopRecordForCli` / `currentCliOf` / `rewindLeafOf` / `pendingRewindOf` 在真实桌面端数据上可用）；等待态 → 自动跟随、等待态 Fork 副本、镜像等待等路径用合成数据（`remote-work/wait-repro*.mjs`，临时 HOME/LOCALAPPDATA）做过端到端脚本验证，但**没有在真实桌面端点击 Rewind 做端到端实测**（避免打断正在进行的桌面端会话）；若桌面端在回退后立即退出或长时间不发消息，手机端会停在「等待桌面端继续…」直到超时（15 分钟）后退出等待。**注意**：桌面端 Rewind 之后、还没发下一条消息的这段窗口里，不能用手机去 `--resume` 旧 cli id「续接」——旧 id 还是记录里的 `cliSessionId`，续接起来的新进程会把手机消息写进一个只属于手机的转录（桌面端看不到）。这正是本服务进入等待态而不拉起子进程的原因。桌面端原地 Rewind 如果只是追加新分支而不缩小文件，手机端会看到新内容追加在旧内容之后（历史不清空）。
- 子代理（Task）内部的工具调用不单独展示（转录里 `isSidechain` 的行被跳过）；**历史回放不再只取最近 500 条**：按转录的对话树重放——从最后一条有效消息沿 `parentUuid` 走到根（压缩边界 `compact_boundary` 行改走 `logicalParentUuid`），把与链上消息共享 `message.id` 的并行兄弟行（同一轮的多个内容块）一并纳入，再补上这些行 `tool_use.id` 引用到的工具结果；上限 8000 条事件 / 32 MB（超限时从最旧的开始截）。实测当前长会话（约 10,600 行转录）回放出 3,200–3,300 条事件、9 个用户气泡、1,259 个工具调用（仅 1 个未配对的在跑工具结果），手机端能看到最早一轮起的全部用户消息。事件很多时手机端首次渲染要等几秒（先白屏再一次性铺开，不是丢消息）。转录里的压缩摘要（`isCompactSummary`）不再被当成用户气泡显示。
- 新会话/续接会话默认以 `default` 权限模式启动，桌面端原来的 `auto` 等模式不会继承（可在手机切换）。
- 通过 `--resume` 续接一个已关闭的桌面端会话后，桌面端 App 列表里仍会保留旧条目；续接出的新转录（`terminal` 入口）在桌面端侧栏以单独一条 CLI 会话行出现（支持 CLI 列表的桌面端上默认 30 秒刷新），两者不会自动合并。手机新建 / Fork / 回退 / 编辑出的分支同样会以桌面端 CLI 会话行出现；分支名、目录取自转录和分支记录，不是桌面端记录。**本机 3P 桌面端的侧栏不列任何 CLI 行（特性 `1985233154` 门控，见上文），换到支持该特性的桌面端或把这些转录经 `/resume` / 深链导入成桌面端 `local_` 记录后才会在桌面端列表里看到。**
- **桌面端数据同步是只读快照**：桌面端打开时才会写这些文件，桥接服务每 3 秒重读一次；在桌面端里改的分组/置顶在手机抽屉里最多延迟几秒出现。移动分组、重命名、置顶、归档、删除只在桥接服务自己的 `overrides.json` 里生效（重命名额外写 `custom-title`），**不会**写回桌面端的 `claude_desktop_config.json` 或会话索引文件。
- **上下文用量**：子进程会话（Fork / 历史 / 新会话）能拿到 CLI 的实时 `get_context_usage`（首轮对话前不可用，会先显示估算值）；只读镜像 / 真同步会话拿不到实时值，按转录里最近一次请求的用量估算（带 `≈` 标记）。**上限优先读设置里的 auto-compact 窗口**：`~/.claude/settings.json`（WSL 会话读 WSL 里的）的 `modelSettings[<模型>].autoCompactWindow`（`/autocompact 400000` 写入这里；键名不带 `[1m]` 后缀，按去掉后缀的模型名匹配），有值时用它覆盖 CLI 上报的 `maxTokens` / 硬编码兜底（`[1m]` → 1M，否则 500K），并标注 `auto-compact: settings`；没配过时才用 CLI 的窗口或兜底值。桌面端账本来自 `usage-ledger`，只统计桌面端记录的轮次。
- **旁聊**：子进程会话用 CLI 的 `side_question` 控制请求；只读/真同步用一个常驻的 fork 副本旁聊子进程（第一个问题冷启动要几秒，之后追问复用同一进程、很快），一次只处理一个问题，要等回答返回才能问下一个，不能中途打断；「＋ 新对话」后改为不带主会话上下文的空白子进程（同样 `--no-session-persistence`、不带工具），只靠客户端带的 history 连续追问。CLI 的 `side_question` 本身是无状态的——连续追问靠的是客户端每次把之前的问答作为 history 发上来。旁聊历史在桥接服务的内存里（按当前活动会话）和当前页面/App 进程里各存一份，不写入任何会话转录；手机全部断开 / 切换会话 / 停止镜像时旁聊子进程被回收；切换会话时本地旁聊历史与「新对话」状态一并清空。
- **活动状态行**：真同步 / 只读镜像下由转录的 `user` 行 / `api-request` 行 / `call-started` 行 / 助手 `tool_use` 块与 desktop 注册表的 `status/busy` 推算；子进程会话由 CLI 的流式事件推算。已用时统一按**本轮起点**（最后一条用户消息的时间，压缩续跑后的 `api-request` 兜底）累加，不再用注册表里可能过期的 `promptedAt` / `statusUpdatedAt`；新一次 `api-request` 后延迟约 1.3s（TTFT 中位值）才从工具标签切到 `Thinking`，工具 `tool_result` 后不立刻切回 `Thinking`，保持工具标签直到下一步思考真正开始。工具描述转成进行时（只转动词：首个动词以及 `and / then / or`、逗号后的动词），超过 72 字符截断成 `...`；工具没有 `description` 时只显示「工具名 · 摘要」；一次跑多个工具时只显示最近开始的那个；状态行只反映当前正在跑的那一步，历史轮次不保留。桌面端在运行中排队的带图消息（`queued_command` 的 prompt 是 content 块数组）也会还原成用户气泡并重置本轮起点。
- **附件**：单文件 ≤8MB，一次 ≤8 个；图片在 App 里压缩到 ≤1568px JPEG；网页端不压缩（直接 base64 原图）。选择文件在模拟器里没有文件管理器可测，只验证了网页端的文件选择路径。
- 主题/思考显示等设置两端都有：安卓在设置页，网页在「外观与偏好设置」弹窗（5 套主题预览、思考显示、工具默认展开、字号、轮末元信息，保存在浏览器 localStorage；续接副本条在网页端已默认去掉，Fork 入口在「⋯」面板）。网页端另有已保存主机、断线自动重连、会话列表/抽屉搜索、代码块语言头与复制按钮。
- 模型列表来自桌面端 `settings.json` 的 `ANTHROPIC_DEFAULT_*_MODEL*`；若所有别名映射到同一个上游模型，菜单里用 `Fable / Opus / Sonnet / Haiku` 前缀区分，但显示名仍是上游模型名。
- APK 是 debug 签名，仅用于试用。

## 从源码重新构建

```powershell
cd android
# 需要 JDK 17、Android SDK（platform 35、build-tools 35.0.0）；本仓库 tools/ 下已放便携版
$env:JAVA_HOME = "$PWD\..\tools\jdk-17.0.21.1+2"
$env:ANDROID_HOME = "$PWD\..\tools\sdk"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
..\tools\gradle-8.11.1\bin\gradle assembleDebug
```

产物在 `android/app/build/outputs/apk/debug/app-debug.apk`；发布时把它作为 `ClaudeRemote-demo.apk` 上传到 GitHub Releases（APK 不入库）。浏览器客户端直接改 `plugin/remote-bridge/server/public/index.html`，刷新即可。

## 下一步值得做的

1. **并发会话**：目前同一时刻只有一个活动会话；改成每个会话一个 session 对象、按客户端订阅，手机侧才能真正“多标签”。
2. **传输安全**：wss + 设备配对码 + 多令牌，或直接把桥接服务挂在 Tailscale 上。
3. **写回桌面端**：把重命名 / 置顶 / 归档 / 分组同步回桌面端的会话索引与 `claude_desktop_config.json`（需处理桌面端正在运行时的文件锁与冲突）。
4. **真同步里的更多控制**：原生权限模式切换（等待 Claude Code 提供对运行中会话的外部控制通道）；用 `Elicitation` hook 覆盖 MCP 提问；`Stop`/`Notification` hook 把桌面端原生通知推到手机。
5. **子代理进度**：展示 `isSidechain` 事件 / `parent_tool_use_id` 嵌套步骤；文件面板里直接预览图片 / diff。
