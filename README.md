# Claude 远程控制（安卓 + PC 桥接服务）

用手机（安卓 App）远程查看和操控跑在你 PC 上的 Claude Code 会话：会话列表、实时流式输出、工具调用、在手机上**批准/拒绝**权限请求、回答 `AskUserQuestion`、批准计划、中断、切换审批模式。

```
安卓 App ──WebSocket──▶ PC 桥接服务 server.js ──┬─ 只读跟随：桌面端转录 jsonl + 会话注册表
                                                └─ stdin/stdout NDJSON：claude CLI (stream-json)
```

## 目录

| 路径 | 说明 |
| --- | --- |
| `dist/ClaudeRemote-demo.apk` | 可安装的安卓 APK（debug 签名） |
| `server/server.js` | PC 端桥接服务（Node.js + ws，单文件） |
| `server/public/index.html` | 浏览器测试页（同一个服务同时提供，可先用它确认链路） |
| `android/` | 安卓源码（Kotlin + 原生 View + OkHttp，无 AndroidX 依赖） |

## 三类会话

打开 App 后先看到**会话列表**，分两组：

| 会话 | 手机上点开后的行为 |
| --- | --- |
| **桌面端正在运行**（Claude 桌面端里的会话） | 默认进入**只读镜像**：实时跟随转录文件，桌面端里发生的一切手机都能看到。输入/审批仍在桌面端做。点「在手机续接（副本）」会用 `claude --resume <id> --fork-session` 派生一个副本，之后由手机全权控制（发送、审批等），桌面端原会话不受影响。 |
| **历史会话**（`~/.claude/projects` 里已关闭的转录） | 直接 `claude --resume <id>` 续接，手机全权控制。 |
| **手机新建 / 手机控制中** | 桥接服务自己拉起的 `claude` CLI 子进程，手机全权控制。 |

> 为什么不是直接往桌面端正在运行的会话里写：桌面端 App 独占 `claude.exe` 子进程的 stdin/stdout（stream-json 双向管道），外部进程无法插入；CLI 也拒绝并发续接同一会话。Claude Code 内部有会话间消息管道（`cc-msg-*` 命名管道），但令牌由桌面 App 独占，不适合作为稳定的第三方接口。所以采用“镜像 + 派生副本”的方式，既不破坏桌面端，又让手机端拿到完整的发送/审批能力。

> 关于 API 环境：服务会读取 `~/.claude/settings.json` 里的 `env` 块（`ANTHROPIC_BASE_URL` / `ANTHROPIC_AUTH_TOKEN` 等）来启动 `claude` 子进程，所以你这套 API 环境配置可直接用，密钥只留在 PC 上。

## 第一步：在 PC 上启动桥接服务

需要 Node.js 18+。先装依赖（只需一次）：

```powershell
cd server; npm install
```

启动（默认就是多会话模式，不需要任何模式参数）：

```powershell
node server.js --port 8787 --token 123456
```

启动后会打印本机/局域网地址、令牌和新会话默认目录。PC 上先用浏览器打开 `http://127.0.0.1:8787/` 填令牌点连接确认，再试手机。

### 命令行参数

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--port` | `8787` | 监听端口 |
| `--cwd` | 当前目录 | 手机新建会话时的默认工作目录 |
| `--token` | 随机 6 位 | 手机端连接令牌 |
| `--model` | 桌面端默认模型 | 手机新建/续接会话时传给 `claude --model`；不传则续接沿用原会话的模型 |
| `--permission-mode` | `default` | 手机侧子进程的默认权限模式（`default`/`acceptEdits`/`plan`/`auto`…） |
| `--session` | 不指定 | 启动后自动打开某个会话（把活动会话通过 `/ws` 共享给所有已连接设备） |

## 第二步：安卓端连接

1. 把 `dist/ClaudeRemote-demo.apk` 装到手机（Android 8.0+）。
2. 手机和 PC 连同一个 Wi-Fi，打开 App，填服务启动时打印的**局域网地址** `ws://<PC的IP>:8787/ws` 和令牌，点“连接”。
3. 进入**会话列表**：顶部“正在运行”是桌面端会话（可点开只读镜像，或点右侧「续接」直接派生副本），下面是历史会话；右上角「＋ 新会话」输入目录即可新建。
4. 进入可写会话后：底部输入发送；顶栏右侧 **审批**（循环切换 默认 → 接受编辑 → 计划 → 自动判断）、**中断**（打断当前回合）、**← 会话**（返回列表）。
5. 权限审批卡片：
   - 普通工具：`允许` / `始终允许`（把本次 `permission_suggestions` 一并交给 CLI，后续同类操作不再询问）/ `拒绝`
   - `AskUserQuestion`：逐题点选选项或填写“其他回答”，再「提交回答」
   - `ExitPlanMode`：展示计划全文，`批准并开始执行` 后自动切到 `acceptEdits`
6. 只读镜像状态下底部有提示条和「在手机续接（副本）」按钮，输入框禁用。

### 连不上时

- Windows 防火墙可能拦了 8787 端口：在弹窗里允许 Node.js，或手动放行入站 TCP 8787。
- 模拟器（如 MuMu）里 App 的流量可能到不了宿主机局域网，用 ADB 反向转发：`adb reverse tcp:8787 tcp:8787`，App 里填 `ws://127.0.0.1:8787/ws`（MuMu 实测用这个已跑通）。
- 不放心明文走局域网的话，用 Tailscale/ZeroTier 组一个私有网络，填 Tailscale 的 IP 即可。

## 已验证的行为（MuMu 模拟器 / Android 12 实测）

- 会话列表：桌面端运行中的 3 个会话 + 最近 80 条历史会话，带“桌面端 · 运行/空闲”“手机控制”“历史”标签与时间。
- 点开桌面端空闲会话 → 只读镜像回放 41 条历史 + 实时状态；发送被拦截并提示。
- 点「在手机续接（副本）」→ 派生副本（新 sessionId），手机发消息、写文件审批「始终允许」→ 文件落盘、回合结束。
- 历史会话续接（`--resume`）：发消息得到回复；审批卡片 → 允许后文件写出；拒绝后文件不创建、Claude 如实回复未执行。
- 新建会话：`new_session` → 发送 → 流式输出 → 回合结束。
- 审批重发：服务端断线/重连后 `attached.pending` 会带上未决请求，新设备也能接着审批。
- 多个客户端（手机 + 浏览器/测试脚本）同时连上，都收到 `attached` / `history` 与后续广播。

## 已知限制

- 活动会话是**全局单例**：同一时刻所有设备看同一个会话（谁最后 attach 就跟谁），没有按用户隔离；令牌是单用户共享令牌，无 TLS（仅适合本机/局域网/私有网络试用）。
- 只读镜像不解析桌面端正在等待的权限气泡（它只在桌面 App 内存里，转录文件里没有）；需要手机审批请用「续接副本」。
- 子代理（Task）内部的工具调用不单独展示（转录里 `isSidechain` 的行被过滤）；每个会话历史只保留最近 500 条事件回放。
- 新会话/续接会话默认以 `default` 权限模式启动，桌面端原来的 `auto` 等模式不会继承（可在手机顶栏切换）。
- 通过 `--resume` 续接一个已关闭的桌面端会话后，桌面端 App 列表里仍会保留旧条目；两者不会自动合并。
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

产物在 `android/app/build/outputs/apk/debug/app-debug.apk`。浏览器测试页直接改 `server/public/index.html`，刷新即可。

## 下一步值得做的

1. **并发会话**：目前同一时刻只有一个活动会话；改成每个会话一个 session 对象、按客户端订阅，手机侧才能真正“多标签”。
2. **传输安全**：wss + 设备配对码 + 多令牌，或直接把桥接服务挂在 Tailscale 上。
3. **镜像内联审批**：给桌面端会话接 `PreToolUse` hook 或复用其 `cc-msg` 管道，让只读镜像也能在手机上直接审批，无需派生副本。
4. **子代理进度**：展示 `isSidechain` 事件 / `parent_tool_use_id` 嵌套步骤，以及上下文用量、模型切换。
