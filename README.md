# 自动压缩（auto-compaction）补丁 — alpha02 版 v1

把 alpha07 的上下文自动压缩搬到你这版（alpha02）上，界面一点没动。
照着 alpha07 的做法写的，不是直接复制：只改 Agent 聊天这部分，游戏、暂停菜单、
设置、Display/Lossless 都没碰。

## 改了什么（9 个文件，+215 / -6）

| 文件 | 改动 |
|---|---|
| agent/AgentChat.kt | `AgentMessage` 加 `compaction` 标记；`AgentChat` 接口加 `compact()` |
| agent/env/PiAgentChat.kt | 核心：`compact()`（发 `{"type":"compact"}`，180 秒超时，防重入闸）、`maybeAutoCompact()`（每轮收尾后检查占用，逼近窗口就后台压）、`history()` 里读到自动压缩被关就发 `set_auto_compaction` 重新打开；`rpc()` 加超时参数 + `rpcLock`（后台压缩与下一轮的回话不互相抢行） |
| agent/env/PiHistoryMapper.kt | `compactionSummary` 的消息映射成一条带「已压缩」标记的助手消息 |
| agent/ui/AgentConversationState.kt | `compacting` / `compactFailed` 状态 + 手动 `compact()`（压完重读历史） |
| agent/ui/AgentPanel.kt | 用量弹窗接上压缩按钮 |
| agent/ui/AgentUsage.kt | 用量弹窗里加「立即压缩上下文」按钮（占用>0 且窗口>0 才显示） |
| agent/ui/AgentScreen.kt | 压缩摘要的消息上加「上下文已压缩」标签 |
| res/values/strings.xml、values-zh/strings.xml | 4 条新文案 |

## 怎么用（Termux，仓库根目录 ~/nx2androidX）

```
unzip -o "$HOME/storage/downloads/auto-compaction-alpha02-v1.zip"
```

```
git add -u
```

```
git commit -m "feat(agent): auto-compaction for long chats"
```

```
git push origin android
```

```
gh workflow run "Android app" --repo linoooqwq/hai --ref android
```

构建好、确认是新包再下载安装（别下早了，装成旧包）。

## 怎么测

1. 打开一个以前聊得很长的会话（或者新开一局多聊几轮），看面板头部的占用环。
2. 占用逼近窗口时，下一轮收尾后应该自动压一次：占用数字掉下来，历史里出现一条带
   「上下文已压缩 · 以下是引擎对早前轮次的摘要」的消息，之后继续聊不会「失忆」。
3. 也可以手动按：点用量（面板头部的占用环）→「立即压缩上下文」，等几十秒，
   压完历史重读，摘要卡片和占用都是新的。压失败会显示「压缩失败，会话未变」。

## 注意

- 压缩是引擎真跑一轮摘要，要几十秒，按钮会显示「压缩中…」，别连点。
- 1×1 测识图探针和这个没关系，不用测它。
- 如果按了按钮一直失败（用量弹窗显示「压缩失败」），可能是手机里带的 pi
  比支持 compact 的版本旧：App 发的指令引擎不认。这时把结果告诉我，
  我们再确认 pi 的版本。

## 故意没做的事

- **没加「每个模型自己填上下文窗口」**：那要动 5 个文件（模型配置、弹窗、存盘、
  models.json、进程指纹），是另一个功能。自动压缩用的是引擎自己报的窗口，
  你的模型（GLM、qwen3-vl-plus 等）引擎都认得，够用了。以后某个模型窗口
  报得不对再加。
- **没动游戏、暂停菜单、设置、Display/Lossless**：这个补丁只碰 Agent 聊天。
- **没升版本、没改包名**：还是 com.nx.android，alpha02 的界面原样。
