# Claude 远程控制 Demo（安卓 + PC 桥接服务）

用手机（安卓 App）远程操控跑在你 PC 上的 Claude Code 会话：实时看流式输出、看工具调用、在手机上**批准/拒绝**每一次权限请求。

```
安卓 App ──WebSocket──▶ PC 桥接服务 server.js ──stdin/stdout NDJSON──▶ claude CLI (stream-json)
```

## 目录

| 路径 | 说明 |
| --- | --- |
| `dist/ClaudeRemote-demo.apk` | 可安装的安卓 APK（debug 签名，1.4MB） |
| `server/server.js` | PC 端桥接服务（Node.js + ws，单文件） |
| `server/public/index.html` | 浏览器测试页（同一个服务同时提供，可先用它确认链路） |
| `android/` | 安卓源码（Kotlin + 原生 View + OkHttp，无 AndroidX 依赖） |

## 两种模式

| 模式 | 启动参数 | 说明 |
| --- | --- | --- |
| **桌面端镜像（默认）** | `node server.js --mode desktop` | 只读同步 Claude 桌面端正在运行的会话：读取 `~/.claude/sessions/<pid>.json` 会话注册表和 `~/.claude/projects/<路径>/<sessionId>.jsonl` 转录文件，实时推送到手机。输入仍在桌面端 App 里做。 |
| CLI 桥接（旧 demo） | `node server.js --mode cli --cwd D:\proj` | 服务自己起一个 `claude` CLI 子进程，手机可发消息、审批权限。 |

桌面端镜像可选参数：`--session <id或名字片段>` 指定会话（默认取最近活跃的桌面端会话），`--cwd <项目目录>` 按工作目录筛选。桌面端会话结束后，服务每 3 秒轮询注册表，出现新的桌面端会话会自动切换过去。

> 镜像模式为什么是只读：桌面端 App 持有 `claude.exe` 子进程的 stdin/stdout（stream-json 双向管道），外部进程无法插入。Claude Code 内部有会话间消息管道（`cc-msg-*` 命名管道，`SendMessage` 工具），但令牌由桌面 App 独占，不适合作为稳定的第三方接口。

## 第一步：在 PC 上启动桥接服务

需要 Node.js 18+。先装依赖（只需一次）：

```powershell
cd server; npm install
```

默认就是桌面端镜像模式，直接启动：

```powershell
node server.js --port 8787 --token 123456
```

启动后会打印本机/局域网地址、令牌，以及被镜像的桌面端会话名。PC 上先用浏览器打开 `http://127.0.0.1:8787/` 填令牌点连接确认，再试手机。想用旧的 CLI 桥接模式加 `--mode cli --cwd D:\your\project`。

> 关于 API 环境：服务会读取 `~/.claude/settings.json` 里的 `env` 块（`ANTHROPIC_BASE_URL` / `ANTHROPIC_AUTH_TOKEN` 等）来启动 `claude` 子进程，所以你现在这套 API 环境配置可直接用，密钥只留在 PC 上。

### 命令行参数

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--port` | `8787` | 监听端口 |
| `--mode` | `desktop` | `desktop`=镜像桌面端会话（只读）；`cli`=自起 CLI 子进程 |
| `--session` | 最近活跃 | 镜像模式：按 sessionId 前缀或会话名片段选会话 |
| `--cwd` | 当前目录 | CLI 模式：Claude 会话的工作目录；镜像模式：按目录筛选桌面端会话 |
| `--token` | 随机 6 位 | 手机端连接令牌 |
| `--model` | 不指定 | 传给 `claude --model` |
| `--permission-mode` | `default` | 默认权限模式（`default`/`acceptEdits`/`plan`/`bypassPermissions`…） |

## 第二步：安卓端连接

1. 把 `dist/ClaudeRemote-demo.apk` 装到手机（Android 8.0+）。
2. 手机和 PC 连同一个 Wi-Fi，打开 App，填服务启动时打印的**局域网地址** `ws://<PC的IP>:8787/ws` 和令牌，点“连接”。
3. 顶部圆点变绿即可对话。发一条会让 Claude 写文件的消息，手机会弹出黄色审批卡片，点“允许”或“拒绝”。
4. 顶栏三个按钮：**审批**（循环切换 默认 → 自动接受编辑 → 计划）、**中断**（打断当前回合）、**新会话**（丢弃当前进程重开）。

### 连不上时

- Windows 防火墙可能拦了 8787 端口：在弹窗里允许 Node.js，或手动放行入站 TCP 8787。
- 模拟器（如 MuMu）里 App 的流量可能到不了宿主机局域网，用 ADB 反向转发：`adb reverse tcp:8787 tcp:8787`，App 里填 `ws://127.0.0.1:8787/ws`（我实测 MuMu 用这个已跑通）。
- 不放心明文走局域网的话，用 Tailscale/ZeroTier 组一个私有网络，填 Tailscale 的 IP 即可。

## 已验证的行为（MuMu 模拟器 / Android 12 实测）

- 登录 → 认证 → 发消息 → 流式文本 → 工具调用卡片 → 权限卡片 → 允许后文件写出 → 回合结束显示耗时/费用。
- 拒绝后文件不会创建，卡片显示“已拒绝 ✗”，Claude 如实回复未执行。
- 第二个客户端（测试脚本）连上后收到完整历史回放，多端状态一致。
- 断线会自动重连（指数退避，上限 2 秒）。

## Demo 的已知限制（有意为之）

- 单会话、单工作目录、单用户令牌，无 TLS（仅适合本机/局域网/私有网络试用）。
- 不支持 `AskUserQuestion`、计划模式确认框等其它交互请求：收到会直接拒绝并提示“暂不支持的交互请求”，避免会话卡死。这些要走 `PreToolUse` hook + 持久化队列才能做对。
- 子代理（Task）内部的工具调用不单独展示；历史只保留最近 500 条事件，重启服务即清空。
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

产物在 `android/app/build/outputs/apk/debug/app-debug.apk`。

## 下一步值得做的（按优先级）

1. **交互请求持久化**：把权限/澄清问题存到队列，App 断线重连后还能看到并回答（官方建议用 `PreToolUse` hook 返回 `defer` 配合 session 恢复）。
2. **传输安全**：wss + 设备配对码 + 多令牌，或直接把桥接服务挂在 Tailscale 上。
3. **配对/多会话**：一对多设备、多工作目录会话列表。
4. **子代理进度**：处理 `--forward-subagent-text` / `parent_tool_use_id` 展示嵌套步骤。
