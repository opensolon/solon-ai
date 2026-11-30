# 排除规则（IgnoreRules）与 .gitignore

包：`org.noear.solon.ai.ignore`（solon-ai-core）。

遍历工作区的组件共用这套规则来决定「递归时跳过什么」，包括终端工具（ls / glob / grep）、代码清单（CodeTalent）、全文索引（LuceneTalent）、技能目录（DefaultSkillCatalog）和宿主的文件面板。

> 排除规则只影响**递归遍历时看不看得见**，不是访问控制。被排除的路径仍然可以按路径直接读写。真正的读写边界由沙箱和挂载决定。

---

## 1. 设计取向

框架只排除版本库目录，其余交给 `.gitignore` 和各使用方。

| 参照 | 做法 |
|---|---|
| opencode | AI 的 grep / find 只硬排除 `**/.git/**`，其余交给 ripgrep 读 `.gitignore`。2026-10 删掉了原先近 30 项的默认目录表 |
| VS Code | `files.exclude` 默认只有 `.git .svn .hg .jj .DS_Store Thumbs.db`；`search.exclude` 另外排除 `node_modules`、`bower_components` |
| Zed | `file_scan_exclusions` 默认是版本库目录、`CVS`、`.DS_Store`、`Thumbs.db` 等 |
| deepseek-harness | 文件树按需列出；侧栏搜索有一份可逐项开关的默认排除表，并遵守 `.gitignore` |

所以：

- **框架默认表**只收版本库目录：`.git .svn .hg .jj`。
- **依赖、构建输出**（node_modules、target、dist……）交给 `.gitignore`。这样 AI 看到的东西和 git 一致，规则也好解释。
- 遍历成本高、又不需要和 git 完全一致的使用方（文件搜索、全文索引），**自带**一份常见重目录名单。框架不提供这份名单：哪些目录算「重」属于应用决策，名单还会随工具链变化（`.nx`、`.output`、`.svelte-kit`……），放进公共 API 每加一个名字都要发版。

---

## 2. 名字规则

`IgnoreRules` 只处理**名字**，也就是单个路径段。它不可变，每个调整方法都返回新实例。

### 2.1 几份名单

判定时按下面的顺序，排在前面的优先：

| 名单 | 作用对象 | 说明 |
|---|---|---|
| `alwaysIgnored` 固定忽略 | 文件和目录 | 任何放行都无效。宿主用它锁定版本库目录 |
| `alwaysVisible` 固定可见 | 只对目录 | 压过排除表、点号隐藏和 `.gitignore`。例如附件目录，藏掉会让功能失效 |
| `ignoredNames` 排除表 | 只对目录 | 默认表 + `ignore(...)` − `unignore(...)` |
| 点号隐藏 `hideDotNames` | 文件和目录 | 名字以 `.` 开头就隐藏；被 `unignore` 过的名字除外 |

排除表只对目录生效，所以名为 `build` 的构建脚本不会因为排除表里有 `build` 而被藏掉。

`unignore` 只做两件事：把名字从排除表里去掉，并豁免点号隐藏。它**不会**压过 `.gitignore`，只有固定可见才能压过。

### 2.2 默认值

```java
IgnoreRules.defaults()             // 排除表 = .git .svn .hg .jj；隐藏点号名；遵守 .gitignore
IgnoreRules.none()                 // 什么都不排除、不隐藏点号名、不遵守 .gitignore
IgnoreRules.defaultIgnoredNames()  // 框架默认表（只读）
```

需要排除依赖、构建输出时自己追加（理由见第 1 节）：

```java
IgnoreRules search = IgnoreRules.defaults().ignore(Arrays.asList("node_modules", "target", "dist"));
```

### 2.3 路径判定

- `isIgnored(name, directory)`：判定单个名字。
- `isIgnoredPath(relative)`：判定相对路径，用在文件事件这类拿不到类型的场景。中间段必然是目录；末段类型未知时，按目录和按文件判定**都**忽略才算忽略。宁可多推一个事件，也不要漏掉可见文件的变更。

### 2.4 名字合法性

`normalize` / `isValidName` 会丢掉空串、`.`、`..`、含 `/ \` 的路径片段，以及含通配符 `* ? [ ] { } !` 的项。这些按字面匹配永远不会命中，收进来只会让人误以为生效了。应用层保存配置时可以用 `isValidName` 给出明确提示。

---

## 3. .gitignore

开关是 `respectGitignore(boolean)`，默认打开。遍历方通过 `gitignoreMatcher(anchor, walkRoot)` 取得匹配器，与名字规则叠加使用。

匹配行为与 git 对齐：

- 读取各层 `.gitignore` 与 `info/exclude`（worktree 按 `commondir` 折算到公共目录）。
- 区分大小写；嵌套仓库重新计算；父目录被排除时，取反规则放不回其中的文件。
- **已跟踪的路径不算忽略**：解析本工作树的 `index`（支持 v2/v3/v4），覆盖已跟踪文件、gitlink 子模块和目录前缀。
- **不在仓库内也生效**：遍历根不在任何仓库里时，以锚点充当仓库根，只读锚点及其下各层的规则，锚点之上一律不读（防止读到 `~/.gitignore`）。

两个参数：

- `anchor`：一般是工作区或挂载根。只遍历其中某个子目录时，用它保证规则和遍历整棵树时一致。为 null，或不是遍历根的上级时，退回遍历根。
- `walkRoot`：用户显式指定的目录。它本身及其上级不参与「父目录被忽略」的判定，所以显式指定一个被忽略的目录时照常能搜。

单参数版本 `gitignoreMatcher(walkRoot)` 等于 `gitignoreMatcher(walkRoot, walkRoot)`。

已知限制：split index 只认主索引里的条目。

---

## 4. 各使用方怎么用

| 使用方 | 规则 |
|---|---|
| TerminalTalent（ls / glob / grep） | 引擎下发的规则，再关掉点号隐藏（ls 有独立的 `show_hidden` 参数）。显式指定的遍历根不按排除表过滤，只有固定忽略挡得住 |
| CodeTalent | 引擎下发的规则 + 各语言自带的排除表（如 Java 的 `target`、Node 的 `node_modules`） |
| LuceneTalent | 未注入时用 `defaults()` 叠加本组件自带的私有重目录名单；注入的规则整体替换，需要的话请自行追加 |
| 技能 / 智能体发现 | 遍历时跳过版本库目录和 `node_modules .venv venv __pycache__`（包内 `CatalogDirs`）。不跳过 `build`、`dist`：它们可能就是某个技能的名字，或者是技能自己的产物目录 |
| DefaultSkillCatalog 技能文件清单 | 引擎下发的规则并入上面那份名单；通过 `FindOptions.skipDirectory` 在遍历时就剪掉，避免 node_modules 先占满 500 条名额 |

### 4.1 挂载层：FindOptions.skipDirectory

```java
source.find(path, FindOptions.builder()
        .maxDepth(3).maxEntries(500).filesOnly(true)
        .skipDirectory(name -> rules.isIgnored(name, true))
        .build());
```

- 按目录名判定；命中的目录既不返回，也不进入。
- 搜索起点本身不受影响。
- `FileMountSource`、`ClasspathMountSource`、`InMemoryMountSource` 都已实现。

---

## 5. 宿主怎么组装

`IgnoreRules` 不可变，宿主可以按用途各备一套，互不影响。常见的分法：

- **AI 能看到什么**：`defaults()` + 用户自定义，和 git 保持一致；
- **人用的搜索**：在上一套基础上再追加宿主自己的重目录名单；
- **文件树**：从 `none()` 起步，只用 `alwaysIgnored` 固定排除版本库目录，其余全部展示。

具体怎么组装由宿主自己的文档负责，`soloncode` 的 `FilerIgnoreRules` 是一个例子。

---

## 6. 升级说明（4.2.0）

- `IgnoreRules.defaults()` 的排除表从 15 项缩为 `.git .svn .hg .jj`。原先依赖默认表跳过 `node_modules`、`target` 等目录的使用方：
  - 有 `.gitignore` 的项目，基本不受影响；
  - 需要保持旧行为的，自己 `ignore(Arrays.asList("node_modules", "target", ...))` 追加。
- **点号隐藏仍然默认打开**：`defaults()` 的 `hideDotNames` 还是 true，所以 `.github`、`.mvn`、`.vscode` 这类目录在遍历时依旧被隐藏。这次只改了排除表，没动这个开关。终端工具是例外，它本来就用 `hideDotNames(false)`，改由 `ls` 的 `show_hidden` 参数控制。
- 新增 `FindOptions.Builder#skipDirectory`、`FindOptions#skipsDirectory`。
