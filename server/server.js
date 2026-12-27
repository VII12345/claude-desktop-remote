#!/usr/bin/env node
// 服务端已完全内置进插件目录 plugin/remote-bridge/server/（含内置 ws 依赖与网页端）；
// 保留本入口文件以兼容手动执行 `node server/server.js`。
import '../plugin/remote-bridge/server/server.js';
