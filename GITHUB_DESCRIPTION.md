# GitHub 仓库信息（可直接粘贴）

本仓库没有配置 git remote，本机也没有安装 `gh` CLI，所以这些内容没有自动写回 GitHub。
在 GitHub 仓库页面点 **About（右侧齿轮）**，把下面的 Description 与 Topics 粘贴进去即可；README 已更新（含 15 张 App 截图 + 2 张网页端截图）。

## Description（About → Description，建议 120 字以内）

**中文（推荐）：**
> 用手机或浏览器远程操控电脑上的 Claude Code / Claude 桌面端会话：实时流式输出、Markdown 渲染、真同步注入原会话、审批/提问/计划批准、连续工具调用合并成一行、桌面端分组与置顶归档、文件/Git/上下文用量面板、旁聊、模型与思考强度切换、图片与文件上传。安卓 App + Web 客户端 + 单文件 Node 桥接服务 + 随桌面端自动启动的 Claude Code 插件，支持 Windows 与 WSL / Linux。

**English:**
> Remotely view and control your Claude Code / Claude desktop sessions from an Android app or browser: live streaming, Markdown rendering, true sync into running sessions, approvals & AskUserQuestion & plan approval, grouped/collapsible tool calls, desktop-synced sidebar groups, file / Git / context-usage panel, sidechat, model & effort switching, image/file uploads. Android app + web client + single-file Node bridge + auto-start plugin for Windows, WSL and Linux.

**一句话版（如果只想要短描述）：**
> 安卓 App + 网页 + PC 桥接：远程实时查看并操控 Claude Code / Claude 桌面端会话，支持真同步、审批、分组、Git/文件/上下文面板与旁聊。

## Topics（About → Topics，GitHub 最多 20 个）

```
claude-code
claude-desktop
remote-control
android
kotlin
nodejs
websocket
wsl
ai-agent
mobile
```

## Website（可选）

不填，或填你部署的文档地址。

## 建议的 Release 说明（如果要打 v0.4.0 tag）

标题：**v0.4.0 — 桌面端级界面：分组抽屉、详情面板、工具组折叠、Markdown 渲染、附件、主题重做**

- 新增：新建对话可选项目（最近项目列表，带运行状态 / WSL 标记 / 会话数）
- 新增：左侧会话抽屉，分组与 Claude 桌面端同步（置顶 / 手动分组 / 未分组 / 已归档），每行「⋯」菜单支持重命名、置顶、归档、移动分组、Fork、删除
- 新增：右侧详情面板（操作 / 文件 / Git / 上下文 / 旁聊 Sidechat）
- 新增：底部信息胶囊（项目 · 位置 · 分支 · 模型 effort · 上下文 %）与模型/思考强度/Ultracode 弹层
- 新增：输入框左侧「＋」附件菜单（拍照 / 图片多选 / 文件），图片以 base64 直接发给 Claude
- 新增：连续的工具调用默认合并收成一行（`N 次工具调用 · Bash ×34 …`），点击展开整组，组内每个工具再点看输入/输出；网页端同样支持
- 新增：助手正文与旁聊回答的 Markdown 渲染（标题 / 粗体 / 斜体 / 行内代码 / 围栏代码块 / 列表 / 引用 / 表格 / 链接），App 与网页端都支持
- 变更：设置里的开关改为胶囊样式（圆形滑块 + 滑动动画）
- 新增：竖屏手机布局；横竖屏切换重排；界面加入淡入 / 滑入 / 弹层动画
- 变更：去掉绿色主题，默认「石墨蓝」，5 套主题（石墨蓝 / 锌灰 / 午夜蓝 / Claude 暖橙 / 浅色）
- 变更：输入框上方「续接副本」条默认隐藏，改为设置开关「显示「续接副本」条」；Fork 入口在「⋯」面板与行菜单
- 修复：带附件的用户气泡在窄屏被压窄裁剪；切换主题返回聊天页后内容为空；多个别名映射到同一上游模型时菜单项无法区分
- 下载：`dist/ClaudeRemote-demo.apk`（debug 签名，Android 8.0+）

## 建议的仓库简介（如果你之后推到 GitHub 并想用 gh 一次设置）

```bash
gh repo edit --description " remotely view and control Claude Code / Claude desktop sessions from Android or browser (live sync, approvals, sidebar groups, files/Git/context panel, sidechat)" --add-topic claude-code --add-topic android --add-topic remote-control --add-topic websocket --add-topic nodejs
```
