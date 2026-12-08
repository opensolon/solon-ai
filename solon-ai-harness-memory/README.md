# solon-ai-harness-memory — 长期记忆

`solon-ai-harness` 的插件之一，提供跨会话的长期记忆（文件型记忆，参照 ZCode / Claude Code 的 auto memory）：

- 记忆是挂载来源上的 md 文件：每条记忆一个文件，另有一份由模型维护的 `MEMORY.md` 索引；
- **没有专用工具**：模型用通用文件工具（read / write / edit / rm / glob / grep）按逻辑路径 `@workspace-memory/`、`@user-memory/` 读写删；
- 来源是任意 `MountSource`：本地目录用 `FileMountSource`，换成数据库等实现不用改记忆逻辑，也不需要落盘；
- 宿主从装配到运行期只接触一个类：`MemoryExtension`。

包名：`org.noear.solon.ai.harness.extension.memory`（文案在子包 `i18n`）。本模块只依赖核心契约 `solon-ai-harness-core`，不依赖其它插件。

相关文档：引擎构建与配置见 [core README](../solon-ai-harness-core/README.md)；服务端约定见 [SAAS.md](../solon-ai-harness-core/docs/SAAS.md)。

---

## 一、装配

```java
MemoryExtension memory = MemoryExtension.builder()
        .workspaceSource(FileMountSource.of(Paths.get(workspace, ".soloncode/memory")))   // @workspace-memory（本项目）
        .userSource(FileMountSource.of(Paths.get(userHome, ".soloncode/memory")))       // @user-memory（跨项目）
        .extractEnabled(false)   // 每轮结束后的后台提取，缺省关
        .build();

HarnessEngine engine = HarnessEngine.of(workspace, ".soloncode/")
        /* ... */
        .extensionAdd(memory)
        .build();
```

| Builder 方法 | 缺省 | 说明 |
|---|---|---|
| `workspaceSource(MountSource)` | — | 本工作区（项目）记忆，挂为隐藏的 `@workspace-memory` |
| `userSource(MountSource)` | — | 跨项目的用户记忆，挂为隐藏的 `@user-memory`；两个来源至少配一个，否则 `build()` 抛出 |
| `indexLimit(scope, 行数, 字符数)` | 工作区 200 / 25000，用户 100 / 12000 | `MEMORY.md` 索引的加载上限，超出截断并提示 |
| `extractEnabled(boolean)` | `false` | 每轮结束后后台提取（每轮多一次模型调用） |
| `extractModel(String)` | 本轮主会话的模型 | 后台提取用的模型（换成别的模型就命中不了主会话的提示词缓存） |
| `extractMaxTurns(int)` | `5` | 后台提取的回合上限 |
| `command(boolean)` | `true` | 是否注册 `/memory` 命令 |

运行期：`setEnabled(Boolean)`（同时控制才能、拦截器、后台提取与 `/memory`，挂载保留不动）、`setExtractEnabled(boolean)`、`setExtractModel(String)`。宿主不再需要记忆时，不装配本扩展即可。

## 二、工作方式

| 项 | 说明 |
|---|---|
| 文件格式 | frontmatter：`name` / `description` / `metadata.type`（user / feedback / project / reference），正文是一个事实；feedback、project 类型附 `**Why:**` 与 `**How to apply:**` |
| 挂载 | 两个来源包成纯虚拟视图（`VirtualMountSource`）后在挂接时 `addMount` 为隐藏挂载：文件工具一律走 `MountSource` 接口，本地目录与数据库等来源同一条路径；不进 shell，模型无法用 bash 绕过 |
| 别名 | 宿主构建期已有同名挂载时挂接报错（不悄悄顶掉）；未启用的作用域不占别名；摘除扩展时撤掉 |
| 只挂主代理 | 与 ZCode 只在主会话启用一致：才能与拦截器经 `onAgentBuild` 挂到 `main`；子代理（含写了 `*` / `**` 的）都不带。主代理需要 write / edit / rm，宿主全局禁用时挂接会告警 |
| 加载 | 系统提示词里放固定规则与各作用域的 `MEMORY.md` 索引（去 frontmatter 与 HTML 注释，超出上限截断并提示）；只随记忆文件变化，与用户输入无关。记忆正文不自动加载，由模型按索引 `read` |
| 索引对账 | 索引由模型维护、可能漏写。每次加载时顺带比一次索引与实际文件：没进索引的文件（最多列 20 个）、索引里指向的已删文件，作为提示附在索引块里；只改记忆正文不影响版本 |
| 运行中途 | 记忆在后台被改（提取完成、宿主调用 `notifyChanged()`）时，下一步推理前追加一条索引更新消息；代理自己写的不通知 |
| 后台提取 | `extractEnabled(true)` 时，主代理一轮正常结束后在后台**接着主会话的上下文再问一句**（与 ZCode 同）：用主代理、按本轮生效的配置（模型、语言、系统提示词、才能、工具、工具上下文、作用域），消息是本轮结束时的工作记忆（深拷贝）加一条提取指令（「分析上面最近约 N 条」，附现有记忆清单）。请求前缀与主会话最后一次请求一致，能命中提示词缓存，模型也看得到前文。工具清单与主会话相同，执行时只放行 read / glob / grep / ls / write / edit / rm 且只限记忆目录，其余以拒绝结果返回；在临时会话里跑，不写进主会话；最多 5 回合。调度与 ZCode 一致：同一会话同时只跑一个，运行期间只留最新快照（快照是完整上下文，不会漏），「最近约 N 条」按游标之后的新消息累计；本轮已直接写过记忆或没有像样的用户发言时跳过；失败不推进游标，下一次连同新消息一起处理。本轮中途被压缩、本轮第一条消息已不在时，本轮新消息从最后一条用户发言算起。删除会话或关闭引擎时中止正在进行的那次。有提取在执行时 `isQuiescent` 为 false |
| `/memory` | 整理记忆（合并重复、删除过时、修复索引、纠正放错目录的条目并汇报），相当于手动触发的整合；正文按启用的目录生成，参数作为补充要求（如 `/memory 删掉关于 JDK 的`）；只声明任务意图，由引擎按普通消息执行。宿主在构建期 `commandLoad` 的同名 md 命令先注册，会覆盖内置的 |

## 三、宿主管理面板

```java
MemoryExtension memory = engine.getExtension(MemoryExtension.class).orElse(null);
for (MemoryScope scope : memory.getScopes()) {
    MountSource source = memory.getSource(scope);          // 与模型经 @xxx-memory 读写的是同一份
    List<MemoryManifestEntry> files = memory.scanManifest(scope);
    MemoryIndex index = memory.loadIndex(scope);           // 截断与对账后的 MEMORY.md
}
// 增删改之后：
memory.notifyChanged();   // 运行中的会话下一步收到索引更新

// 索引与文件对不上时（index.getOrphans() / getMissing()）增量修复：
memory.syncIndex(scope);  // 补上漏写的文件、去掉指向已删文件的行，模型写的行原样保留；改动后自动通知
```

索引由模型维护，面板不宜整份重生成或直接编辑它：增删改一条记忆时只跟着改它那一行，对不上时用 `syncIndex`。

## 四、旧数据

4.2 及以前 `solon-ai-talent-memory` 的 Md 存储（`<userId>__<key>.md`）用 `MemoryMigrator.migrateIfNeeded(source, type)` 原地转换为新格式，由宿主在构建前调用：只迁 `shared__` 前缀（未开会话隔离时的写法）与无前缀的条目，已过期的与会话隔离留下的只备份不迁；原文件一律备份到 `.legacy-<日期>/`，完成后写 `.migrated` 标记，可重复执行；同一目录的并发调用串行执行。

## 五、与 ZCode 的对应

| ZCode | 本模块 |
|---|---|
| `context/sections/memory.ts`、`dynamic-sections.ts`（规则） | `MemoryTalent`（i18n 规则段） |
| `memory/index-content.ts`（截断、去注释、警告） | `MemoryStore#loadIndex` |
| `memory/recall/manifest.ts`（清单） | `MemoryStore#scanManifest` |
| `memory/extraction.ts`（提示词、游标、单任务、合并、跳过） | `MemoryExtraction`、`MemoryExtractionScheduler` |
| `runtime/helpers/project-memory-agent.ts`、`memory/memory-agent-loop.ts`（复制主会话上下文、沙箱、回合上限） | `MemoryExtractor`、`MemoryExtractGuard` |
| `runtime/helpers/project-memory*.ts`（只在主会话、后台改动后重新公告） | `MemoryExtension`、`MemoryInterceptor` |
| Dream 整合 | `/memory`（手动触发） |

除门面 `MemoryExtension` 与只读数据类（`MemoryScope`、`MemoryIndex`、`MemoryManifestEntry`）、迁移工具 `MemoryMigrator` 外，其余类都是包内实现。
