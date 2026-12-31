
### 可测试目标

* Trae
* Dify
* Cherry Studio


### 待定


*  mcp channel 概念改为 transport （并保持兼容）???


### v4.3.0

升级必读（不兼容或行为变化；需要改代码的接口见下方对照表）：

* 调整 solon-ai-mcp `McpClientProvider` 不填 `protocol` 时改为自动协商：先用新协议探测（限时 min(5 秒, timeout / 2)），不支持再回退旧协议。只支持旧协议的服务第一次使用多一次探测，可用 `.protocol(McpProtocol.LEGACY)` 或配置 `protocol: legacy` 避免；sse 一律旧协议；使用新协议时 `getClient()` 等旧协议专属方法抛 `UnsupportedOperationException`
* 调整 solon-ai-agent 移除 `autoRethink`：`maxTurns` 小于等于 0 表示不限，达到上限后再给一个收尾回合让模型总结，可用 `ReActTrace.isMaxTurnsReached()` 判断（**不兼容**）
* 调整 solon-ai-harness `maxTurns` 缺省由 20 改为 0（不限）
* 调整 solon-ai-agent / solon-ai-harness 上下文压缩只按 Token 比例触发，不再按消息条数；`CompressionStrategy.compress` 增加 `CompressionContext` 参数（**不兼容**）；单条消息自动上限封顶 32,000 Token（显式 `setPerMessageCap` 不受影响）
* 调整 solon-ai-agent `ContextCompressionInterceptor` 压缩后保留的近期原文减少（`setTokenTargetRatio`，缺省 0.3），压缩次数随之减少；设为 1.0 接近旧行为
* 调整 solon-ai-harness 默认压缩策略由 `KeyInfoExtraction + Hierarchical` 组合改为单一 `HierarchicalCompressionStrategy`（每次压缩少一次模型调用），摘要长度上限由 500 调为 2500 Token；需要组合策略时用 `Builder.compressionInterceptor(..)` 自行装配
* 调整 solon-ai-agent `simple` 历史策略的截断起点按块对齐（块长为 `sessionWindowSize` 的一半，2 ~ 8 条），同一块内历史前缀不变、可命中提示词缓存（原来会话超过窗口后每轮都后移、历史整段不命中）；实际带的条数变为 N 到 N + 块长 − 1（harness 缺省 12 ~ 17 条）
* 调整 solon-ai-agent / solon-ai-harness 上下文压缩触发比例缺省由 0.75 改为 0.8（`maxContextLengthRatio` / `compressionThreshold`，见 docs/ContextCompression.md DR-8）：条数维度删掉后主要靠这个比例作安全阀，0.8 少一次无谓压缩；小窗口配大 `max_tokens` 的模型可用 `compressionThreshold(..)` 压回
* 调整 solon-ai-harness 子代理开关与并发上限改名为 `task` 系（`subagentEnabled` / `setSubagentEnabled` / `isSubagentEnabled` → `taskEnabled` / `setTaskEnabled` / `isTaskEnabled`；`subagentDefaultConcurrency` 及 `get` / `setSubagentDefaultConcurrency` → `taskDefaultConcurrency` / `getTaskDefaultConcurrency` / `setTaskDefaultConcurrency`，各含 Builder 同名方法），旧名标为弃用仍可调用；子代理总开关在框架层仍是合法配置，是否允许关掉由宿主决定
* 调整 solon-ai-harness 后台子任务缺省跨轮存活（`taskCrossRound`，缺省 true），完成后缺省自动唤醒父代理再跑一轮（`taskCompletionDelivery`：缺省 `WAKEUP`，`QUIET` 只在下次推理前送达）；连续唤醒上限 `taskMaxConsecutiveWakes`（缺省 0 不限）
* 调整 solon-ai-harness 后台任务结果以一条 user 角色的自动通知送达父代理（metadata `source=task_notification`，即 `TaskTalent.SOURCE_TASK_NOTICE`），宿主展示历史时请按此区分，不要显示成用户消息
* 调整 solon-ai-harness 工具组 `*` / `**` 新增 `rm`（按路径审批），不再包含 `code`、`memory`（代理定义里写了只告警一次）
* 调整 solon-ai-harness 长期记忆改由新插件 solon-ai-harness-memory 提供，solon-ai-talent-memory 不再发布，引擎上的记忆配置与方法、内置代理 `memory-extract` 已删除（**不兼容**）；旧数据用 `MemoryMigrator.migrateIfNeeded(source, type)` 原地迁移
* 调整 solon-ai-harness 去掉 CODE.md 机制，删除 `getCodeTalent()`，项目说明统一用 `AGENTS.md`（**不兼容**）
* 调整 solon-ai-harness 不再依赖 solon-ai-talent-lsp：去掉 `lsp` 工具、write/edit 写入后的诊断与 read 后的预热，删除 `getLspTalent()`、`getLspServers()`、`addLspServer(..)`、`removeLspServer(..)`、`Builder.lspServerAdd(..)`（**不兼容**）。语言服务器的缓存与状态同步（尤其 Java 下）误报多，改由模型自己运行项目的编译/检查命令；内置代理 `explore` / `plan` 不再声明 `lsp`，工具组 `*` / `**` 不再包含 `lsp`（代理定义里写了只告警一次）。solon-ai-talent-lsp 模块本身保留，还想用时自行依赖它，在扩展里装配（见下方对照表）
* 调整 solon-ai-harness 项目规范新增总预算（`projectRulesMaxBytes`，缺省 64KB，超出部分截断，`<=0` 不限），单个文件读取上限由 1MB 降为 512KB
* 调整 solon-ai-harness goal / loop 统一提交程序轮（`ProgramRound`），删除 `GoalExecutor` / `LoopExecutor` / `LoopOutcome`（**不兼容**）；loop 无宿主认领时由 core 无头执行（`HarnessHost.Builder.programRuns(false)` 只关闭本宿主的认领）；loop 提示词以 `@名字` 开头时交给该子代理
* 调整 solon-ai-core OpenAI 官方端点缺省按会话发送 `prompt_cache_key`（只发会话标识的摘要）；options 里显式写的 `prompt_cache_key` 优先，配置的缓存键可用 `{session}` 占位
* 调整 各方言切换模型或端点后，不再回放只对原模型有效的思考与签名；Anthropic 兼容端点（Kimi、MiniMax、Qwen 等）回放无签名的思考（选项 `anthropic_thinking_require_signature` 可显式指定）；Responses 只对 DeepSeek 回放其他模型的思考（选项 `responses_foreign_reasoning_replay` 可显式指定）
* 调整 solon-ai-talent-cli `read` / `grep` 单次返回上限由 128KB 降为 50KB
* 调整 solon-ai-harness `task_wait` 不带 `task_id` 时，一次返回本轮全部后台任务的结果
* 调整 solon-ai-talent-cli 技能的模型侧协议对齐 opencode（**不兼容**）：4 个技能工具（`skillread` / `skilllist` / `skillsearch` / `skillrefresh`）合并为一个 `skill(name)`，工具组 `skill` 只展开为它（`ToolName` 与权限规则里写了旧名的按 `skill` 处理，不必改；旧方法不再保留）；技能清单不再按数量分 SUMMARY / LIST / SEARCH 三档，一律为 deepseek-harness 风格的 `<available_skills>`（每行 `` - `名称`: 描述 ``，名称能唯一定位时写短名、否则写完整标识（规则公开为 `SkillTalent.referenceName(SkillCatalog, SkillDescriptor)`，宿主的 `$技能名` 补全按它插入；名字里的 `&` 不转义，照抄才能加载），按标识排序；选定技能的预加载与清单同口径匹配选择名（短名重名时不再静默跳过）；没有描述的技能不进清单（同 opencode，仍可按名字加载；被选定时照常列出，只写名字）；技能目录里嵌套的 SKILL.md 不再当成另一个技能（同 opencode）；`disable-model-invocation` 认 `true/yes/on/1`（同 opencode 与 deepseek-harness，原来只认 `true`）；代理定义里按技能限权的规则（`skill` + 技能名，如 `deny skill deploy`）现在生效：按调用的技能名匹配，完整标识与短名两种写法都能命中，换写法绕不过（同 opencode 的单技能权限；原来拿整个参数串匹配，永远对不上）；用户消息里的 `$技能名` 不做解析，只是普通文字（指令与没写时一样，靠用法说明与工具描述「用户点名的技能先加载」引导模型）；有可加载的技能时 `skill` 工具总是提供（不受视野与自动发现开关影响），所以用户点名的技能（含隐藏技能、清单外的）任何时候都能加载，只有可用名单与禁用列表能挡住；`skill` 按短名加载时，若短名重名但模型可加载的只有一个就加载它，有多个就报错并列出它们的完整标识（只列可用名单内、未禁用的），转义 `& < >`；引导语、清单、用法说明的结构与文案同 deepseek-harness 的清单模板）；删除 `SkillCatalog.searchDescriptors(..)`（不再有搜索工具，自定义 `SkillCatalog` 实现去掉该方法即可）；加载结果为 `<skill_content>`（去掉 frontmatter，写明根目录，文件清单最多 10 条、确实截断时才标「取样」、没有附带文件不出空块，正文超 10 万字符截断），不再提示「反复回顾」；加载未命中时节流重扫一次目录（30 秒内最多一次）；frontmatter `disable-model-invocation: true` 的技能不进清单（模型不会自己想到用它），但用户点名时 `skill` 照常加载（同 opencode 的 `autoinvoke=false`）；清单全量列出、不设总预算（同 deepseek-harness）：单条描述压成单行，超过 `catalogDescriptionMaxLength`（新增，缺省 500，最小 3，同 deepseek-harness）截到上限减 3 再加 `...`；成本随技能数线性增长（约 150 token / 个），技能多时由宿主收窄可见范围（可用名单、智能体声明的 `skills`、`discoveryEnabled(false)`）
* 调整 solon-ai-talent-cli 选定技能缺省不再预加载正文（`preloadCharLimit` 缺省由 12000 改为 0）：选定只收窄清单，并在清单后提示「以上技能是为本次对话选定的，动手前先加载」；`disable-model-invocation` 的技能被选中时也进清单（选定即点名，否则输入框技能选择器选了等于没选），避免每一轮都占上下文；需要时显式设置预算
* 调整 solon-ai-core 工具架构中 `Object` 类型由 `{"type":"object","properties":{},"required":[]}` 改为空架构 `{}`（任意 JSON 值），影响 `Object`、`Object[]`、`List<Object>`、未指定具体类型的泛型字段及返回 `Object` 的输出架构；由 snack4-jsonschema `objectAsAnyValue` 提供可选基础支持，通用 JSON Schema 缺省行为不变
* 调整 solon-ai-mcp 启用 `enableOutputSchema` 时，只有输出架构根类型为 object 的工具（POJO、Map 等）才声明 `outputSchema`、返回 `structuredContent`；返回 `Object`、集合、数组的工具只返回文本（MCP 规范要求 `outputSchema.type` 为 `"object"`）
* 调整 solon-ai-core `com.knuddels:jtokkit` 标为可选依赖（有3M，改由 solon-ai-agent 作为必选引用）

新增：

* 新增 solon-ai-talent-semantic（预览），支持业务术语、语义模型、按需上下文及只读概念探索工具，见 [SemanticTalent](docs/semantic-talent.md)。
* 添加 solon-ai-mcp 客户端支持 MCP 新协议（2026-07-28）：`protocol(..)`（`auto` / `legacy` / `modern`，配置项同名）、`probeTimeout(..)`、`getProtocol()`、`discover()`；新协议专属选项（`callTimeout`、`listen` 等）只在使用新协议时生效
* 添加 solon-ai-harness-memory 文件型长期记忆插件：`Builder.extensionAdd(MemoryExtension.builder()...build())` 装配，全家桶 `solon-ai-harness` 已包含；含 `/memory` 命令与索引同步（`syncIndex`）；每轮后台提取可选（`extractEnabled`，缺省关闭，开启后每轮多一次模型调用）
* 添加 solon-ai-harness 用户级项目规范（`Builder.projectRulesSourceAdd(ProjectRulesSource.ofUser(..))`，如 `~/.xxx/AGENTS.md`）
* 添加 solon-ai-harness 代理定义可选 `maxTurns`；技能自动发现开关 `skillDiscoveryEnabled`（缺省 true，关闭后没有技能选择时不列技能清单；技能工具仍在，用户点名的技能照样能加载）
* 添加 solon-ai-harness 后台子代理任务开关 `taskAsyncEnabled`（缺省 true；关闭后只提供同步的 `task`，委派策略换成逐个委派）
* 添加 solon-ai-harness 宿主接口：`TaskNoticeEvent`、`TaskTalent.META_TASK_REPORT`（工具结果上的任务报告）、`ProgramDispatcher#held` / `HostSink#taskHeld`（缺省方法）、`GoalExtension.SOURCE_GOAL` / `LoopExtension.SOURCE_LOOP`
* 添加 solon-ai-talent-cli `rm` 工具（非空目录需 `recursive=true`，单次最多 500 项，工作区根与挂载根不可删）
* 添加 solon-ai-mount `VirtualMountSource`：把任意来源包成纯虚拟视图（隐藏本地路径，不可用 shell）
* 添加 solon-ai-core 跨模型切换时的历史兼容：`MessageOrigin`、`ProtocolStateReplay`、`ToolCallIdNormalizer`
* 添加 solon-ai-agent 压缩增强：任务锚点（摘要时附上本轮任务，最多 1000 Token，`taskAnchor(false)` 关闭）、整段对话模式（`conversationMode`，缺省关闭）、压缩指标（`ContextSizeEvent.getTrigger()` 等）
* 修复 solon-ai-agent 摘要请求的用量未计入 `ReActTrace#getMetrics()`（压缩也是模型调用，整段对话模式下输入可达整段上下文）：现在计入主指标，并经新增的 `ContextSizeEvent.getSummaryUsage()` 给出本次压缩中摘要请求的用量（独立累加器，不含压缩期间的其它调用）；此前 `RunUsage`、`maxBudgetUsd` 等基于指标的预算会少算（有行为变化）
* 添加 solon-ai-harness `Builder.compressionConversationMode(Boolean)`（缺省 false）：引擎自建的压缩策略启用整段对话模式，摘要请求复用推理请求的提示词缓存；**需先配好 `cacheControl`（或模型级缓存控制）**，没配缓存时请求从一段文本变成整段对话加工具定义、全额付费且更易被截断。只对引擎自建的拦截器生效
* 添加 solon-ai-agent `StopLoopInterceptor.excludeTools(..)`
* 添加 其它公开方法：`SessionSelections.effectiveAgentOf(..)`（上一轮实际执行的代理）、`ReActOptions.getSystemPrompt()`、`ReActOptionsAmend.getMaxTurns()`、`ReasonTask.buildRequestMessages(..)` / `applyRequestOptions(..)`、`CompressionUtil.truncateHeadTail(..)` 等；扩展在 `onAttach` 中可调用 `addMount` / `removeMount`

优化：

* 优化 solon-ai-agent 压缩摘要改为「交接记录」写法，过期区与保护段合并为一次摘要调用
* 优化 solon-ai-harness 子代理结果附说明：其中的指令不代表用户，防止子代理读到的内容夹带指令
* 优化 solon-ai-harness 默认循环检测排除 `task_wait`（自定义 `StopLoopInterceptor` 需自行 `excludeTools`）
* 优化 solon-ai-mcp `getServerInstructions()` 不再每次发请求，服务不可达时不再拖慢每一轮
* 优化 solon-ai-mcp 输出架构：不把 MCP 协议结果类型当成业务输出架构；MCP outputSchema 不列 required 字段，structuredContent 中 Date 输出 ISO-8601 时间，工具返回 null 时返回可读的工具错误

修复：

* 修复 solon-ai-agent 上下文压缩丢消息、保留区断档、最新一组被整组删除、旧摘要被重复总结等问题
* 修复 思考模式下 DeepSeek、Kimi、Gemini 3（含 OpenAI 兼容端点）带工具的第二次请求返回 400（老会话首次请求会有一次提示词缓存不命中）
* 修复 solon-ai-harness `/clear` 后子会话被写回、上一轮执行轨迹未清
* 修复 solon-ai-harness-steer 子代理运行时的插话没来得及注入、转入排队后，续发改由主代理执行（现交回原来那个子代理）
* 修复 solon-ai-harness 审批续跑、`/continue` 与 `TraceUtil` 按会话级子代理选择取代理和执行轨迹：等审批时切换了子代理、或这一轮由 `@子代理` 发起时，批准后续跑空转。现在优先用上一轮实际执行的代理，并随会话快照保存，重启后仍能续跑挂起的审批
* 修复 solon-ai-harness 会话级子代理选择（`setSessionAgent`）对新一轮不生效：没带代理的输入（IM、后台任务完成后唤醒的一轮、goal、loop、续发时没带代理的排队项）一律交给主代理。现在与模型、技能、MCP 一样回退到会话级选择；`selectedAgent("")` / `explicitAgent("")` 表示本次明确用主代理（有行为变化）
* 修复 solon-ai-harness 运行期修改 `setMaxTurns` / `setModelRetries` 等对已建好的主代理不生效；`compressionDefaultContextLength` 构建期不生效（未配置 contextLength 的模型原来一直按 128k 计算）
* 修复 solon-ai-harness `xmllint` 的写文件写法被当作只读命令自动放行
* 修复 solon-ai-agent `StopLoopInterceptor` 用户停止后仍注入循环提醒
* 修复 solon-ai-core `talentAdd(index, talent)` / `defaultTalentAdd(index, talent)` 的 index 不生效
* 修复 solon-ai-talent-text2sql 手动指定的 `schemaMode` 被覆盖、`readOnly(false)` 时无法执行写操作
* 修复 solon-ai-mcp stdio 服务不应用配置的 `timeout`
* 修复 solon-ai-talent-gateway MCP 网关对新协议服务的报错处理
* 修复 solon-ai-mcp 启用 `enableOutputSchema` 后，MCP 协议结果被误声明为工具输出架构，以及日期、可空字段导致 structuredContent 校验失败
* 修复 solon-ai-core 工具参数为 `Object[]`、`Map<String, Object[]>` 等时，生成的架构把元素限定为 JSON 对象，严格校验的客户端拒绝字符串、数字等参数（gitee IL23QA）
* 修复 solon-ai-mcp 启用 `enableOutputSchema` 后，返回集合或数组的工具声明了不合规的 `outputSchema`，且调用时因输出校验失败而报错
* mcp-sdk 升为 2.2.0



接口变更对照表（相对 v4.2.0，只列需要改代码的）：

| 旧接口（v4.2.0）                                                                                                             | 新接口（v4.3.0）                                                                                                                                                                                                                                                                                                                                                                                                                                         |
|------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `CompressionStrategy.compress(chatModel, maxRetries, trace, messages)`                                                       | 末尾增加 `CompressionContext` 参数（直接调用内置策略时补 `null`）                                                                                                                                                                                                                                                                                                                                                                                        |
| `ReActOptions.getInitialMaxTurns()` / `getInitialMaxSteps()` / `addMaxTurns(..)`                                             | `getMaxTurns()`；`addMaxTurns` 已删除                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `AgentI18nKeys.REACT_REASON_RETHINK`（资源 key `react.reason.rethink`）                                                      | `AgentI18nKeys.REACT_REASON_MAX_TURNS`（资源 key `react.reason.max_turns`，自定义了语言包的要改）                                                                                                                                                                                                                                                                                                                                                        |
| `HarnessEngine.Builder.compressionThreshold(maxMessages, maxContextRatio)`                                                   | `compressionThreshold(maxContextRatio)`                                                                                                                                                                                                                                                                                                                                                                                                                  |
| `HarnessEngine.getCodeTalent()`                                                                                              | 无（需要时在扩展 `onAgentBuild` 里自行 `defaultTalentAdd`）                                                                                                                                                                                                                                                                                                                                                                                              |
| `HarnessEngine.getLspTalent()` / `getLspServers()` / `addLspServer(..)` / `removeLspServer(..)` / `Builder.lspServerAdd(..)` | 无。仍要 LSP 时自行依赖 `solon-ai-talent-lsp`，写一个扩展装配：`onAttach` 里 `m = new LspManager(engine.getWorkspace())`、`m.registerServer(..)`、`t = new LspTalent(m, engine.getWorkspace())`、`m.setDiagnosticsCallback(t::updateDiagnostics)`，要写入后诊断再加 `engine.getTerminalTalent().setFileDiagnosticsHook(t::reportFileDiagnostics)`；`onAgentBuild` 里 `defaultTalentAdd(t)`；`getToolNames()` 返回 `lsp`；`onDetach` 里 `m.shutdownAll()` |
| `GoalExecutor` / `LoopExecutor` / `addExecutor(..)` / `LoopExtension.Builder.defaultExecutor(..)`                            | 宿主用 `HarnessEngine.addProgramDispatcher(..)` 接管程序轮                                                                                                                                                                                                                                                                                                                                                                                               |
| `LoopOutcome`                                                                                                                | `RoundResult`（`submitProgram(..)` 的结算结果，用 `getReason()` / `getFinalText()` / `getDropCause()` / `getError()` 读取）                                                                                                                                                                                                                                                                                                                              |
| `solon-ai-talent-memory`、`Builder.memoryProvider(..)` / `memoryEnabled(..)` 等                                              | `solon-ai-harness-memory`：`Builder.extensionAdd(MemoryExtension.builder()...build())`，开关用 `setEnabled(..)`                                                                                                                                                                                                                                                                                                                                          |
| `getMemoryTalent()` / `isMemoryEnabled()` / `setMemoryEnabled(..)`                                                           | `engine.getExtension(MemoryExtension.class)`                                                                                                                                                                                                                                                                                                                                                                                                             |
| `SkillTalent.skillread(..)` / `skilllist(..)` / `skillsearch(..)` / `skillrefresh(..)`                                       | `skill(name, allowed, locale)`（返回 `ToolResult`）；列清单用 `getInstruction(prompt)`，刷新用 `getSkillCatalog().refresh()`                                                                                                                                                                                                                                                                                                                             |
| `SkillCatalog.searchDescriptors(..)`                                                                                         | 已删除（自定义实现去掉该方法；需要按关键词找技能时过滤 `getDescriptors()`）                                                                                                                                                                                                                                                                                                                                                                              |
| `HarnessEngine.Builder.apiServerAdd(name, ApiSource)`                                                                        | `apiServerAdd(ApiSource)`；旧重载仍可用，但键改为 `getDocUrl()`（**行为变化**：`removeApiServer(docUrl)` 才能删掉）                                                                                                                                                                                                                                                                                                                                      |

以下只是改名或不再生效，旧方法标为弃用、仍可调用：`getModelOrNil` 系列改为 `getModelOrNull` / `getModelOrDefault` / `getChatModelOrNull` / `getChatModelOrDefault`；`AgentManager.getAgentOrNil` 改为 `getAgentOrNull`；`getHarnessSessions()` 等目录方法改为 `getHarness*Dir()`；`getMcpServer` / `getApiServer` 改为 `getMcpClient` / `getApiClient`；`getUserDir()`（要工作区用 `getWorkspace()`，要会话目录用 `getSessionCwd(session)`）；`ContextCompressionInterceptor` 带 `maxMessages` 的构造器与 `copyWith(int)`（改用 `(CompressionStrategy)` 构造器与 `copyWith()`）、`setMaxMessages`、`setMessageTriggerFactor`；`autoRethink` 相关方法；`setCompressionThreshold(maxMessages, ratio)`、`getCompressionMaxMessages()`；`ToolName.TOOL_MEMORY` / `TOOL_CODE` / `TOOL_LSP`（不再装配任何东西）；`SkillTalent.summaryThreshold` / `listThreshold` / `searchThreshold`（不再起作用，调用时打一次 WARN）；`subagentEnabled` / `setSubagentEnabled` / `isSubagentEnabled` 改为 `taskEnabled` / `setTaskEnabled` / `isTaskEnabled`；`subagentDefaultConcurrency` 及 `get` / `setSubagentDefaultConcurrency` 改为 `taskDefaultConcurrency` / `getTaskDefaultConcurrency` / `setTaskDefaultConcurrency`（`task` 系名字与工具名对齐；只关后台并行用 `taskAsyncEnabled`）。


### v4.2.0

* 新增 solon-ai-harness-host 模块（HarnessHost 宿主骨架：提交、停止、流式输出、多租户与会话管理）
* 新增 solon-ai-harness-goal、solon-ai-harness-queue、solon-ai-harness-steer、solon-ai-harness-loop 会话插件（目标、积压队列、插话、定时循环）
* 新增 solon-ai-repo-zvec 阿里 Zvec 向量库适配
* 添加 solon-ai-core 国际化（solon-i18n）支持：`AiI18n` / `I18nMessages`，agent、harness 及各 talent 的提示词与返回文案按请求语言输出（工具描述不做国际化）
* 添加 solon-ai-core `Prompt.locale()`、`Prompt.locale(Locale)` 请求语言访问
* 添加 solon-ai-core `Talent.description(Prompt)` 方法（`description()` 标为弃用）
* 添加 solon-ai-core `AiSwitchable` / `AbsSwitchable` 统一开关接口（才能、拦截器、命令、扩展的 `isEnabled` / `setEnabled` 归到这里，用法不变）
* 添加 solon-ai-core `AiConfig.concurrency` 模型级并发上限
* 添加 solon-ai-core `IgnoreRules` 忽略规则（支持 .gitignore，判定与 git 对齐）
* 添加 solon-ai-core `MediaBlock.getFilePath()` 方法
* 添加 solon-ai-agent 请求级 `role` / `instruction` / `systemPrompt` / `locale` 设置（`ReActOptionsAmend`、`TeamOptionsAmend` 等），以及 `ReActOptionsAmend.attrPut`
* 添加 solon-ai-agent `ReActTrace.getRunLocale()`、`ReActTrace.getActingCallId()` 方法
* 添加 solon-ai-agent `HITLAction` 枚举（APPROVE / REJECT / SKIP），支持跳过
* 添加 solon-ai-agent 会话历史模式 `HistoryMode` / `HistoryPolicy`
* 添加 solon-ai-mcp 客户端服务描述（`McpServerParameters.description`、`McpClientProvider.getDescription()` / `getServerInfo()` / `getServerInstructions()`）
* 添加 solon-ai-mcp 服务端 `ServerHttpHeaderValidator` 接入（`Builder.httpHeaderValidator`），未配置校验器时启动告警
* 添加 solon-ai-harness `HarnessEngine.handle(HarnessInput)` 统一输入受理入口（命令、HITL 审批、附件、子代理提及、忙时排队/拒绝一并处理）
* 添加 solon-ai-harness `interrupt(session, InterruptMode)`、`status(session)`、`getSessionOrNull`、`removeSession`、`HarnessResult`、`HarnessEnginePool`、`DeployMode` 等引擎接口
* 添加 solon-ai-harness 后台子任务工具 `task_start` / `task_wait` / `task_stop`；子任务可带 `task_id` 接着做，子会话挂在父会话之下
* 添加 solon-ai-harness AGENTS.md 项目规范支持（`ProjectRulesTalent`，开关 `projectRulesEnabled`）
* 添加 solon-ai-harness 技能 / MCP 选择（`HarnessInput.selectedSkill` / `selectedMcp`）与子代理按名禁用（`Builder.disallowedAgentsAdd`、`AgentManager.disallowAgent`）
* 添加 solon-ai-harness `HarnessExtension` 生命周期与会话钩子（`onAttach`、`onDetach`、`onAgentBuild`、`onInput`、`onRequestAssemble`、`onSessionInterrupt`、`contributeSessionStatus`、`onSessionRemove` 等）
* 添加 solon-ai-talent-gateway MCP 网关服务目录模式与 `list_server_tools` 工具；发现结果带参数签名；按「服务 → 工具」定位（新增 `server_name` 参数）
* 添加 solon-ai-mount `MountListener`、`FindOptions.skipDirectory`，以及 `MountSourceContract` 契约测试（test-jar 发布）
* 优化 solon-ai-core 模型选项在发请求前统一递归还原为强类型（选项之间复制只合并不转换，gitee IKW7WQ）
* 优化 solon-ai-talent-cli `ls` / `grep` / `glob` 支持 .gitignore（不在 git 仓库内也生效，已跟踪的文件不算忽略）
* 优化 solon-ai-talent-cli `read` / `edit` / `write` / `grep` 文件编码处理（只认 UTF-8 与 BOM，`read` 首行注明编码，不写坏非 UTF-8 文件）
* 优化 solon-ai-talent-cli `ls` / `glob` / `grep` 性能（结果不变）
* 优化 solon-ai-talent-cli 文件与 bash 工具改为返回 `ToolResult` 并标记成败（`bash` 非零退出码不算失败）
* 优化 solon-ai-talent-gateway 三个网关失败统一返回报错结果，只在请求确定未送达时重试
* 优化 solon-ai-dialect-anthropic `ToolMessage.isError()` 为 true 时发出 `is_error`（原来只读 metadata）
* 优化 solon-ai-mount 技能 / 子代理目录只在相关挂载变化时刷新
* 调整 solon-ai-talent-mount 更名为 solon-ai-mount（升为通用 IO 抽象，包名 `org.noear.solon.ai.talents.mount` 改为 `org.noear.solon.ai.mount`）（**不兼容变更**）
* 调整 solon-ai-harness 源码迁入 solon-ai-harness-core，solon-ai-harness 改为只做引用的聚合包（包名不变）
* 调整 solon-ai-talent-cli `TodoTalent` 迁到 solon-ai-talent-todo 模块（包名改为 `org.noear.solon.ai.talents.todo`）（**不兼容变更**）
* 调整 solon-ai-talent-cli / talent-code / talent-lucene 内置的忽略目录表改为 `IgnoreRules`，默认只排除版本库目录（`.git` 等），依赖与构建目录（node_modules、target、build 等）交给 .gitignore（有行为变化）
* 调整 solon-ai-agent `AgentSessionProvider.getSession(instanceId)` 改为 `getSession(sessionId, parentSessionId, createIfAbsent)`（**不兼容变更**）
* 调整 solon-ai-agent `role` / `instruction` / `systemPrompt` / 语言由 `XxxAgentConfig` 移到 `XxxOptions`（**不兼容变更**）
* 调整 solon-ai-agent 移除 `ReActSystemPromptCn/En`、`TeamSystemPromptCn/En` 及 `AgentSystemPrompt.getLocale()`，语言只由 `locale` 配置决定（**不兼容变更**）
* 调整 solon-ai-agent `SimpleRequest.options(..)` 参数类型改为 `Consumer<SimpleOptions>`
* 调整 solon-ai-harness `HarnessExtension.initialize` / `configure` 更名为 `onAttach` / `onAgentBuild`（**不兼容变更**）
* 调整 solon-ai-harness `multitask` 工具下线，由 `task_start` / `task_wait` / `task_stop` 替代（**不兼容变更**）
* 调整 solon-ai-harness 移除 `generate` 工具（`GenerateTalent`），需要特定角色时委派给 `general` 子代理（**不兼容变更**）
* 调整 solon-ai-harness `multitaskMaxTasks` 改为 `subagentDefaultConcurrency`（原值只影响提示词，现为真实的默认并发上限，超出排队）（**不兼容变更**）
* 调整 solon-ai-harness 命令接口：`CommandContext` 拆为 `CommandInput` + `CommandOutput`，`execute` / `description` / `examples` 改签名，`cliOnly()` 改为 `terminalOnly()`（**不兼容变更**）
* 调整 solon-ai-harness 命令与子代理加载改用 `MountSource`（`CommandRegistry.load`、`MarkdownCommandLoader.loadFrom`）
* 调整 solon-ai-harness `PermissionDecision` 并入 `PermissionBehavior`（**不兼容变更**）
* 调整 solon-ai-harness `prompt` / `resume` 系列标为弃用（改用 `handle`），`createSubagent` 改为 `getAgentBuilder`
* 调整 solon-ai-harness 子代理定义里的 `enabled: false`、`skills`、`mcpServers` 开始生效（原来只解析不生效）（有行为变化）
* 调整 solon-ai-harness 默认审批把 `bash_start` 与 `bash` 一同登记（原来 `bash_start` 不经审批）
* 调整 solon-ai-harness 工具权限 `*`（`TOOL_ALL_PUBLIC`）不再包含 `task`（`task` 归入私域，只在 `**` 中）（有行为变化）
* 调整 solon-ai-harness 沙盒默认值：`sandboxAllowUserHome` 改为 false、`sandboxSystemRestrict` 改为 true（有行为变化）
* 调整 solon-ai-talents 工具方法签名：末尾增加 `__locale` 等参数，多数改为返回 `ToolResult`，原签名删除（直接调用时末尾补 `null`，取 `getContent()`）（**不兼容变更**）
* 调整 solon-ai-talent-gateway 阈值按所在模式命名（`dynamicThreshold` → `fullThreshold`、`searchThreshold` → `listThreshold`，旧方法标为弃用）；原 `listThreshold` 含义改变，需改为 `summaryThreshold`（**不兼容变更**）
* 调整 solon-ai-talent-gateway MCP 网关 LIST 模式由列工具名改为列服务目录（`searchThreshold` 不再起作用）
* 调整 solon-ai-talent-code `CodeTalent.init(cwd)` 改为 `init(cwd, locale)`
* 移除 solon-ai-harness 已弃用的 `ToolPermission`、`getModelOrMain`、`compressionModel`，以及 `Channel`、`getHarnessDownload`、无参 `prompt()`
* 修复 solon-ai-core `talentAdd(index, talent)` / `defaultTalentAdd(index, talent)` 的 index 不生效的问题（现按 index 从小到大激活，同 index 保持注册顺序）
* 修复 solon-ai-talent-text2sql `Text2SqlTalent` 手动指定的 `schemaMode` 被表数量覆盖、`readOnly(false)` 时提示词仍写“只读”且写操作无法执行的问题
* 修复 solon-ai-agent `VectorStoreCompressionStrategy` 的 `recall_history` 每次检索都报错的问题（过滤表达式写成了 `=`）
* 修复 solon-ai-agent 会话落盘遇线程中断时报 `ClosedByInterruptException` 的问题
* 修复 solon-ai-harness 停止父代理时子代理停不下的问题
* 修复 solon-ai-harness 运行期 `setMcpRetries` / `setApiRetries` 未同步到 websearch、codesearch、webfetch 的问题
* 修复 solon-ai-talent-gateway Tool 网关与 MCP 网关中转工具同名互相覆盖的问题（Tool 网关工具更名为 `search_biz_tools` / `get_biz_tool_detail` / `call_biz_tool`）
* 修复 solon-ai-talent-gateway MCP 网关不同服务的同名工具互相覆盖与借名越界；`call_tool` 不再把框架内部参数转发给 MCP 服务
* 修复 solon-ai-talent-cli `edit` 会改坏非 UTF-8 文件、`read` / `grep` 遇坏字节读取失败或漏结果的问题
* 修复 solon-ai-talent-cli 等待命令时吞掉中断标志、导致停止传不到的问题
* 修复 solon-ai-talent-mount `FileMountSource.list()` 单个坏条目导致整次列举失败的问题
* mcp-core、mcp-json-jackson2 升为 mcp-java-sdk 2.1.0


接口变更对照表（相对 v4.1.1）：

| 旧接口（v4.1.1）                                                        | 新接口（v4.2.0）                                                                | 说明                                   |
|------------------------------------------------------------------------|--------------------------------------------------------------------------------|----------------------------------------|
| 依赖 `solon-ai-talent-mount`                                           | 依赖 `solon-ai-mount`                                                          | 包名 `org.noear.solon.ai.talents.mount` → `org.noear.solon.ai.mount` |
| 依赖 `solon-ai-harness`                                                | `solon-ai-harness-core`（只要核心）或 `solon-ai-harness`（聚合）               | 包名不变；扩展建议只依赖 core          |
| `org.noear.solon.ai.talents.cli.TodoTalent`                            | `org.noear.solon.ai.talents.todo.TodoTalent`                                   | 依赖 `solon-ai-talent-todo`            |
| `TodoTalent.setWorkPathHook(..)` / `getTodoPath(..)`                   | `new TodoTalent(MountSource, sessionsDir)`                                     |                                        |
| `Mount.isWriteable()` / `Builder.writeable()`                          | `Mount.isWritable()` / `Builder.writable()`                                    |                                        |
| `MountManager.getSourceMounts()`                                       | `MountManager.getMounts()`                                                     |                                        |
| `MountManager.getSkillCatalog()` / `getAgentCatalog()`                 | `DefaultSkillCatalog` / `DefaultAgentCatalog`                                  | 目录自行订阅挂载变化                   |
| `MountManager.disallowSkill(..)` 等技能禁用方法                        | `DefaultSkillCatalog` 同名方法                                                 | `HarnessEngine` 同名方法不变           |
| `MountManager.getWorkspaceSource()` 返回 `FileMountSource`             | 返回 `MountSource`                                                             |                                        |
| `MountManager.parseRealPath(..)`                                       | 移除                                                                           | 路径展开由宿主处理                     |
| `new MountCapabilities(..)` / `isEditable()` / `isWatchable()`         | `MountCapabilities.builder()`                                                  | 删除 editable、watchable               |
| `TerminalTalent.getIgnoreDirs()`                                       | `TerminalTalent.getIgnoreRules()`                                              | 默认只排除版本库目录                   |
| `LuceneTalent.ignoreNames(..)`                                         | `LuceneTalent.ignoreRules(IgnoreRules)`                                        |                                        |
| `AgentSessionProvider.getSession(instanceId)`                          | `getSession(sessionId, parentSessionId, createIfAbsent)`                       | 不存在且不创建时返回 null              |
| `InMemoryAgentSession::of`                                             | `(id, parentId, c) -> InMemoryAgentSession.of(id)`                             |                                        |
| `XxxAgentConfig.getRole()` / `getInstruction()` / `getSystemPromptFor(..)` / `getLocale()` | `XxxOptions` 同名方法（如 `trace.getOptions().getRole()`）    | ReAct / Simple / Team 同理             |
| `systemPrompt(ReActSystemPromptEn.getDefault())`                       | 默认模板 + `locale(Locale.ENGLISH)`                                            | `TeamSystemPromptCn/En` 同理           |
| `AgentSystemPrompt.getLocale()`                                        | 移除                                                                           | 语言取 `options.getLocale()`           |
| `SimpleRequest.options(Consumer<ModelOptionsAmend<..>>)`               | `SimpleRequest.options(Consumer<SimpleOptions>)`                               |                                        |
| `Talent.description()`                                                 | `Talent.description(Prompt)`                                                   | 旧方法标为弃用；无上下文时传 null      |
| `HarnessExtension.initialize(engine)`                                  | `HarnessExtension.onAttach(engine)`                                            |                                        |
| `HarnessExtension.configure(engine, agentName, builder)`               | `HarnessExtension.onAgentBuild(engine, agentName, builder)`                    |                                        |
| `HarnessEngine.prompt(..)` / `resume(..)`                              | `HarnessEngine.handle(HarnessInput)`                                           | 旧方法标为弃用；无参 `prompt()` 已移除 |
| `HarnessEngine.createSubagent(definition)`                             | `HarnessEngine.getAgentBuilder(definition)`                                    |                                        |
| `HarnessEngine.getAgentOrMain(name)`                                   | `getAgentOrMain(session, name)` / `resolveAgent(session, name)`                | 旧方法标为弃用                         |
| `HarnessEngine.getModelOrMain(name)`                                   | `HarnessEngine.getModelOrDefInstance(name)`                                    |                                        |
| `Builder.multitaskMaxTasks(..)` / `get/setMultitaskMaxTasks(..)`       | `Builder.subagentDefaultConcurrency(..)` / `get/setSubagentDefaultConcurrency(..)` | 现为真实并发上限，超出排队         |
| `Builder.compressionModel(..)` / `getCompressionModel()`               | 移除                                                                           | v4.0.4 起已弃用                        |
| `Builder.toolsAdd(ToolPermission..)` / `ToolPermission`                | `Builder.toolsAdd(ToolName..)` / `ToolName`                                    | `disallowedToolsAdd`、`AgentDefinition.addTools` 同理 |
| `GenerateTalent` / `getGenerateTalent()` / `ToolName.TOOL_GENERATE`    | 移除                                                                           | 定义里的 `tools: [generate]` 会被跳过  |
| `TaskTalent.multitask(..)` / `TOOL_MULTITASK` / `MultiTaskOp`          | `task_start` / `task_wait` / `task_stop`（`TOOL_TASK_START` 等）、`SingleTaskOp` | 按工具名写的权限规则要同步改         |
| `TaskTalent.task(..)` 返回 `String`                                    | 返回 `ToolResult`（末尾增加 `__locale` 参数）                                  |                                        |
| `TaskWrapEvent.isMultitask()` / `getTaskIndex()`                       | `TaskWrapEvent.isBackground()` / `getParentCallId()`                           | 构造器参数同步调整                     |
| `PermissionDecision`                                                   | `PermissionBehavior`                                                           | `PermissionEngine.evaluate`、`BashCommandClassifier.classify`、`XxxToolStrategy.defaultDecision` 同步 |
| `CommandContext`                                                       | `CommandInput`（只读输入）+ `CommandOutput`（输出）                            |                                        |
| `Command.execute(CommandContext)`                                      | `Command.execute(HarnessEngine, CommandInput, CommandOutput)`                  |                                        |
| `Command.description()` / `examples()`                                 | `Command.description(Locale)` / `examples(Locale)`                             |                                        |
| `Command.cliOnly()`                                                    | `Command.terminalOnly()`                                                       |                                        |
| `CommandRegistry.load(Path)`                                           | `CommandRegistry.load(MountSource, dir)`                                       |                                        |
| `MarkdownCommandLoader.loadFromDirectory(Path, registry)`              | `MarkdownCommandLoader.loadFrom(MountSource, dir, registry)`                   |                                        |
| `AgentDefinition.fromMarkdown(..)`                                     | `AgentDefinition.fromParsedMarkdown(Markdown)`                                 |                                        |
| `TerminalTalent.bash/bashStart/read/write/edit/ls/grep/glob(..)` 返回 `String` | 返回 `ToolResult`，末尾增加 `__locale` 等参数                          | 直接调用时末尾补 `null`，取 `getContent()` |
| `TerminalTalent.bashWait(..)` 返回 `String`                            | 返回 `ToolResult`                                                              | 参数不变                               |
| `ClockTalent.now()`、`SkillTalent.skilllist/skillsearch/skillread/skillrefresh(..)`、`MemoryTalent`、`LspTalent.lsp`、`CodeSearchTalent`、`WebSearchDriverTalent`、`WebCrawlerDriverTalent` 等工具方法 | 末尾增加 `__locale` 等参数 | 直接调用时补 `null`                    |
| `CodeTalent.init(cwd)`                                                 | `CodeTalent.init(cwd, locale)`                                                 |                                        |
| `OpenApiGatewayTalent.callApi(..)` 返回 `String`                       | 返回 `ToolResult`                                                              | `searchApis` / `getApiDetail` 末尾增加参数 |
| `McpGatewayTalent` / `ToolGatewayTalent` 的 `searchTools(..)` / `getToolDetail(..)` | 末尾增加 `server_name`（仅 MCP）、作用域与 `__locale` 等参数      |                                        |
| `dynamicThreshold(..)`（OpenApi / Tool / Mcp 网关）                    | `fullThreshold(..)`                                                            | 旧方法标为弃用                         |
| `listThreshold(..)`（OpenApi / Tool / Mcp 网关、SkillTalent）          | `summaryThreshold(..)`                                                         | 旧名仍能编译但含义已变，必须手工改     |
| `searchThreshold(..)`（OpenApi / Tool 网关、SkillTalent）              | `listThreshold(..)`                                                            | 旧方法标为弃用                         |
| `McpGatewayTalent.searchThreshold(..)`                                 | 不再起作用（服务目录上限用 `listThreshold`，按服务数计）                       | 标为弃用                               |
| Tool 网关工具 `search_tools` / `get_tool_detail` / `call_tool`         | `search_biz_tools` / `get_biz_tool_detail` / `call_biz_tool`                   | 避免与 MCP 网关同名                    |
| `ToolGatewayTalent.ToolCallTool` / `McpGatewayTalent.McpToolCallTool`  | 网关自带的中转工具                                                             | 旧类标为弃用                           |


### v4.1.1

* 添加 solon-ai-core `ChatAccumulator` 承担事件归并、终态聚合与方言状态；`ChatDialect` 解析入口调整为 `parseResponseJson(ChatStreamContext, String)`。（**不兼容变更**：第三方方言需同步适配）
* 添加 solon-ai-core ToolMessage.isError 字段
* 添加 solon-ai-agent `AbsReActEvent`
* 添加 solon-ai-agent turnId 替代 reasonId (后者标为弃用)
* 添加 solon-ai-harness Command.runnableWhenBusy 方法（标注对话忙时也可运行，默认否）
* 优化 solon-ai-core `AssistantMessage` thinking/text 双字段及取值方法；新增版本化 `protocolStates` 与类型化 `SearchResult`/`Citation`，弃用但保留旧 `contentRaw`/raw 字段反序列化兼容。
* 调整 solon-ai-core `ChatResponse` 为只读终态结果，新增 `getToolCalls()`、`getBlocks()`、`getSearchResults()`、`getCitations()`；移除多候选、累积器、流状态及请求上下文相关旧方法。（**不兼容变更**）
* 调整 solon-ai-harness `MountDir` 重构为 `MountSource` 接口及相关调整
* 修复 solon-ai-core 空正文、静默空流、工具参数多根/尾随数据、Agent 取消/NPE、Flow 流类型适配、Anthropic 缓存率与叠字等问题；协议状态绑定后深层冻结，OpenAI Responses 解析工作区采用私有命名空间。
* 修复 solon-ai-mcp 增强 MCP 工具结果响应异常处理，确保异常可见并保证响应流正常终止

### v4.1.0

* 添加 solon-ai-core  `docs/chat-event-model.md`，说明事件分组、边界约束、取消语义及第三方方言迁移方式。
* 添加 solon-ai-core 事件模型、`ChatEventFilter`、`ChatEventNormalizer`、`ChatStreamSession` 与 `ChatStreamContext`，支持多内容块、并行工具调用、边界补齐和订阅级状态隔离。
* 添加 solon-ai-core `ChatAccumulator` 承担流式累积与方言状态；`ChatDialect` 解析入口调整为 `parseResponseJson(ChatStreamContext, String)`。（**不兼容变更**：第三方方言需同步适配）
* 添加 solon-ai-agent `ContextSizeEvent.contextLength`，并支持 Harness 默认压缩上下文长度配置。
* 添加 solon-ai-ui-aisdk `AgUiStreamWrapper`；重写 `AiSdkStreamWrapper` 多块状态机并完善取消、异常和结束传播，旧响应流适配方法更名为 `toAiSdkStreamOfResponses`。（**不兼容变更**）
* 优化 solon-ai-core  `EmbeddingModel`、`GenerateModel` 标准/provider/model 信息接口；`EmbeddingConfig.toString()` 增加 standard。
* 优化 solon-ai-core  `AssistantMessage` thinking/text 双字段及取值方法
* 优化 solon-ai-agent  `ReasonTask`、`SimpleAgent`、`SupervisorTask` 的思考/正文边界、终态归约、取消处理与异常结束补位；工具和动作事件统一由 `ActionTask` 发出。
* 优化 solon-ai-talents ChatModel 事件生命周期：内容块按 group/itemId/index 独立管理；`STEP_END` 携带单步 Usage，`RESPONSE_END` 携带累计 Usage，终态默认结束原因为 `stop`。
* 优化 solon-ai-llm-dialects OpenAI Responses、Anthropic、Gemini Interactions 等方言的状态、服务端工具、媒体、引用、拒绝、签名、心跳及错误事件映射。
* 优化 solon-ai-talents Code Talent 扫描缓存、LSP 超时体验及 OpenAI/Anthropic 方言兼容性。
* 调整 solon-ai-core `ChatResponse` 为不可变终态结果，新增 `getToolCalls()`、`getBlocks()`、`getAlternatives()`；移除累积器、流状态及请求上下文相关旧方法。
* 调整 solon-ai-core  Agent 流事件直接携带 `ChatEvent`，移除 `ChatDeltaEvent` 及各类旧 Chunk；Harness 终态统一使用 `RunEndEvent`。（**不兼容变更**）
* 调整 solon-ai-core 流式 API：`ChatModel.stream()` 改为 `Flux<ChatEvent>`。
* 调整 solon-ai-agent 移除 `ReasonDeltaEvent.isFinished()/isError()`；完成状态改取 `RunEndEvent`，异常状态改取 `ReActTrace.isAbnormal()`。（**不兼容变更**）
* 修复 solon-ai-core 空正文、静默空流、工具参数重复、Agent 取消/NPE、Flow 流类型适配、Anthropic 缓存率与叠字等问题。


变更说明：

| 旧接口                             | 新接口                          | 说明 |
|------------------------------------|---------------------------------|------|
| `chatModel:<ChatResponse>stream()` | `chatModel:<ChatEvent>stream()` |      |



### v4.0.6

* 添加 solon-ai-agent Metrics 缓存率计算支持
* 优化 solon-ai-llm 方言工具调用的兼容性处理（有些 toolCalls 参数格式不完整）
* 优化 solon-ai-llm gemini 方言兼容性处理
* 优化 solon-ai-mcp McpTalent 兼容性
* 调整 solon-ai-mcp IMcpHttpServerTransport 接口，完善生命周期（更方便动态增减）

### v4.0.5

* 添加 solon-ai-core ModelOptionsAmend http 定制传递（HarnessEngine->ReActAgent->ChatRequest）
* 优化 solon-ai-mcp 兼容处理无事件类型的SSE消息
* 优化 solon-ai-dialect-openai openai-responses 方言适配
* 优化 solon-ai-harness TaskTalent 增加 maxTasks 限制
* 优化 solon-ai-talent-web CodeSearchTalent，WebsearchTalent 适配
* 优化 solon-ai-talent-memory 引导词及搜索能力
* 优化 solon-ai-talent-cli TerminalTalent 引导词
* 优化 solon-ai-talent-mount MountManager 添加 disallowSkills
* 修复 solon-ai-talent-cli Windows 环境变量可能识别失误的问题
* 修复 solon-ai-talent-gateway OpenApiV2Resolver 可能无限递归解析的问题

### v4.0.4

* 添加 solon-ai-core ModelOptionsAmend.reasoning_effort 统一选项 API
* 添加 solon-ai-core ModelOptionsAmend.thinking 思考模式开关统一选项 API
* 添加 solon-ai-core Prompt.copy 方法
* 添加 solon-ai-core ChatRequestDesc.role, instruction, systemPrompt 方法
* 添加 solon-ai-core AssistantMessage 多模态支持
* 添加 solon-ai-agent HITLStrategy 接口，替代 HITLInterceptor.InterventionStrategy（后者标为弃用）
* 添加 solon-ai-agent ActionChunk, ObservationChunk, ToolExchanger callId 属性
* 添加 solon-ai-agent 新流块 RunStartEvent, RunEndEvent, ReasonStartEvent, ReasonEndEvent 事件块
* 添加 solon-ai-agent 新流块 ToolStartEvent、ToolEndEvent
* 添加 solon-ai-agent 新流块 HITLPendingEvent、HITLDecidedEvent
* 添加 solon-ai-agent 新流块 ActionStartEvent、ActionEndEvent、ReasonDeltaEvent（替代 ReasonChunk）
* 添加 solon-ai-agent 新流块 TeamStartEvent、TeamEndEvent（替代 TeamChunk）
* 添加 solon-ai-agent 新流块 SimpleStartEvent、SimpleEndEvent（替代 SimpleChunk）
* 添加 solon-ai-agent ReActInterceptor onActionStart, onActionEnd 事件
* 添加 solon-ai-agent ReActInterceptor onToolCallStart, onToolCallEnd 事件
* 添加 solon-ai-harness 新的工具权限体系
* 添加 solon-ai-harness ToolName 类，替代 ToolPermission（后者标为弃用）
* 添加 solon-ai-harness AgentDefinition 链式构造方法
* 添加 solon-ai-harness TaskWrapChuck 类，包装子代理的流块，提高子代理调用的透明度
* 优化 solon-ai-core AbstractChatDialect 方言适配
* 优化 solon-ai-agent TeamAgent 相关实现代码
* 优化 solon-ai-agent hitl 实现（以支持多工具批量）
* 优化 solon-ai-agent ContextCompressionInterceptor 压缩算法
* 优化 solon-ai-talent-cli bash 脚本处理
* 优化 solon-ai-dialect-anthropic 方言适配
* 优化 solon-ai-dialect-openai Responses 方言适配
* 优化 solon-ai-dialect-dashscope 方言适配
* 优化 solon-ai-dialect-gemini 方言适配
* 优化 solon-ai-harness 增加 skills 和 agents 局部（分组）动态刷新能力
* 调整 solon-ai-agent ToolCallEndEvent 替代 ObservationChunk, ToolCallStartEvent 替代 ActionChunk（后者标为弃用）
* 调整 solon-ai-agent ReActInterceptor onToolCallEnd 替代 onObservation，onToolCallStart 替代 onAction（后者标为弃用）
* 调整 solon-ai-agent ContextCompressionInterceptor 取消 maxTokens，由 maxContextLengthRatio 替代
* 调整 solon-ai-agent ContextCompressionInterceptor 取消 chatModelSupplier 参数（标为弃用）
* 调整 solon-ai-agent AgentChunk 更名为 AgentEvent
* 调整 solon-ai-harness 重构 hitl 实现
* 调整 solon-ai-harness getModelOrMain 标为弃用，由 getModelOrDefInstance 替代
* 调整 solon-ai-harness 取消 compressionMaxTokens，由 compressionMaxContextRatio 替代
* 修复 solon-ai-core ChatModel.stream 内部多次请求可能卡死的问题
* acp-sdk 升为 0.14

### v4.0.3

* 新增 solon-ai-loop 插件
* 新增 solon-ai-talent-code 才能插件（从 solon-ai-harness 分离出来）
* 新增 solon-ai-dialect-gemini gemini-interactions 方言适配
* 添加 solon-ai-core Talent.setEnabled 方法（提供接口级的开关设置）
* 添加 solon-ai-core 方言缓存控制机制
* 添加 solon-ai-agent ReActTrace.agentName 字段（不再从 config 获取）
* 添加 solon-ai-agent SimpleTrace.agentName 字段（不再从 config 获取）
* 添加 solon-ai-talent-cli TerminalTalent.maxCharacterLimit 设置
* 优化 solon-ai-dialect-x 方言解析
* 调整 solon-ai-harness GenerateTool 更名为 GenerateTalent（方便动态启用/禁用）
* 修复 solon-ai-core 方言结束时没有 choice 时，不会触发最后一个 stream 输出的问题（造成无法获取 getUsage）
* mcp McpSchema.Sampling 类添加 `@JsonIgnoreProperties(ignoreUnknown = true)` 增加兼容性

### v4.0.2

* 添加 solon-ai-harness allowToolReset,disallowToolReset 方法
* 添加 solon-ai-harness 子代理 ContextSizeChunk 流传递
* 优化 solon-ai-agent ContextCompressionInterceptor 对单条消息超过 maxTokens/2 进行限制（避免上下文溢出）
* 优化 solon-ai-talent-cli TerminalTalent.grep 参数（采用正则匹配，并增加 include 参数，）
* 优化 solon-ai-talent-cli TerminalTalent.bash 参数（增加 max_output_chars 参数，对输出限流）
* 优化 solon-ai-talent-cli TodoTalent 返回内容，增加各状态数据描述
* 优化 solon-ai-talent-web CodeSearchTalent，WebfetchTalent，WebsearchTalent 返回格式
* 调整 solon-ai-talent-memory 接口 MemorySolution.Factory 改为 MemorySolutionProvider
* 重构 solon-ai-core EmbeddingOptions 参数合并逻辑，将字符串类型的配置值自动转换为布尔、整数或浮点等强类型
* tika 升为 2.9.4

### v4.0.0

* 变更 solon skill “概念”改为 solon talent（避免与 agent skill 的冲突）
* 新增 mcp-core（替换之前的 mcp-sdk，保持与官方相同命名）
* 新增 mcp-json-jackson2
* 新增 solon-ai-sandbox
* 新增 solon-ai-mcp MCP_2025_11_25 协议支持（支持 ServerTransportSecurityValidator 签权）
* 新增 solon-ai-talent-mount 才能插件（原 PoolManager 独立出来）
* 添加 solon-ai-talent-openapi OpenApiSkill.removeApi 方法
* 添加 solon-ai-talent-openapi ApiSource 超时配置支持
* 添加 solon-ai-talent-gateway McpGatewaySkill 专门处理 mcp（ToolGatewaySkill 可以处理所有工具）
* 添加 solon-ai-talent-cli TerminalTalent 系统级沙盒限制支持
* 添加 solon-ai-core ChatOptions:httpCustomize 方法
* 添加 solon-ai-core Talent::isEnabled 方法
* 添加 solon-ai-core AiConfig::standard（替代 provider 之前的作用）
* 添加 solon-ai-core ReActAgent::getModel 方法
* 添加 solon-ai-agent ReActInterceptor.onReasonStart 事件方法
* 添加 solon-ai-agent AgentTrace.getOriginalPrompt, getWorkingMemory 方法
* 添加 solon-ai-agent AgentTrace.getRunId 方法
* 添加 solon-ai-agent AgentChunk.getRunId 方法
* 添加 solon-ai-agent TeamAgent 添加初心标记
* 添加 solon-ai-agent ToolExchanger 类
* 添加 solon-ai-mcp McpClientProvider allowedTools, disallowedTools 工具控制机制
* 添加 solon-ai-harness bashAsyncEnabled 开关
* 添加 solon-ai-harness HarnessEngine.removeApi 方法
* 添加 solon-ai-harness HarnessProperties.mountPools 属性（替代 skillPools，后者标为弃用）
* 添加 solon-ai-harness 用 McpGatewaySkill 替换 ToolGatewaySkill（更有争对性）
* 优化 solon-ai-agent 初始化时（rest）添加快照持久化
* 优化 solon-ai-harness AgentFactory `edit` 权限添加 `read`、`write` 控制
* 优化 solon-ai-agent ContextCompressionInterceptor 压缩时机（从 onObservation 改为 onReasonStart），并增加系统词大小
* 优化 solon-ai-agent ContextCompressionInterceptor 增强上下文压缩拦截器中过期区 tool-use 原子序列的追溯保护，并完善文档注释
* 优化 solon-ai-agent ContextCompressionInterceptor 算法，增加 tools token
* 优化 solon-ai-dialect-openai OpenaiResponses 协议兼容性
* 调整 solon-ai-core 取消 ChatConfig.reasoningFieldName 配置（这个配置不合理）
* 调整 solon-ai-core 移除 SkillProvider 类
* 调整 solon-ai-core 移除 toolAdd(Object) 方法（指向不明，容易出错）
* 调整 solon-ai-core 移除 defaultToolAdd(Object) 方法（指向不明，容易出错）
* 调整 solon-ai-agent 移除 toolAdd(Object) 方法（指向不明，容易出错）
* 调整 solon-ai-agent 移除 defaultToolAdd(Object) 方法（指向不明，容易出错）
* 调整 solon-ai-mcp McpClientProperties 默认不启用心跳（之前默认为 30 心跳一次）
* 调整 solon-ai-mcp McpProviders 更名为 McpClientProviders
* 调整 solon-ai-agent ActionChunk：ActionChunk 更名为 ObservationChunk；ActionStartChunk 更名为 ActionChunk
* 调整 solon-ai-agent ReActInterceptor.onAction,onObservation: toolName,args,result 合并为 toolExchanger（并允许修改）
* 调整 solon-ai-agent ReActInterceptor.onReason 更名为 onReasonEnd（和 onReasonStart 凑成一对）
* 调整 solon-ai-agent ReActAgent.maxSteps 更名为 maxTurns（保持行业习惯）
* 调整 solon-ai-agent SummarizationInterceptor 更名为 ContextCompressionInterceptor（更符合语义）
* 调整 solon-ai-talent-cli PoolManager 实现细节，并添加 refresh(alias)
* 调整 solon-ai-talent-cli 技能标识由 aliasPath 统一改为 name，并优化技能池加载逻辑及代码格式
* 调整 solon-ai-talent-web WebfetchTool 更名为 WebfetchTalent; WebsearchTool 更名为 WebsearchTalent; CodeSearchTool 更名为 CodeSearchTalent
* 调整 solon-ai-talent-diff ApplyDiffTool 更名为 ApplyDiffTalent；ApplyPatchTool 更名为 ApplyPatchTalent
* 调整 solon-ai-harness HarnessEngine 打断与 HarnessProperties 关联（后者删除），避免耦合影响未来的调整
* 调整 solon-ai-harness HarnessEngine 移除 mainModel 字段（减兴缓存麻烦）
* 移除 solon-ai-skill-browser（包太大了，没必要）
* 移除 solon-ai-skill-restapi （由 solon-ai-talent-gateway 替代）
* 移除 solon-ai-skill-toolgateway （由 solon-ai-talent-gateway 替代）
* 移除 mcp-sdk（由 mcp-core 替代）
* 修复 solon-ai-mcp WebRxStreamableHttpTransport 没有 event 的消息会出错的问题（优化非规范兼容）
* 修复 solon-ai-mcp WebRxStreamableHttpTransport 没有 contentType 的消息会出错的问题（优化非规范兼容）
* 修复 solon-ai-agent ContextCompressionInterceptor 压缩后可能会引起 ToolMessage 无法对齐的问题
* mcp-sdk 升为 1.1.3


变更对照表：

| 旧方法或参数                                            | 新方法或参数                                            |   |
|---------------------------------------------------|---------------------------------------------------|---|
| `ReActInterceptor.onAction(,toolName,args,)`      | `ReActInterceptor.onAction(,toolExchanger,)` |   |
| `ReActInterceptor.onObservation(,toolName,args,)` | `ReActInterceptor.onObservation(,toolExchanger,)` |   |
|                                                   |                                                   |   |
| `(toolName, args)` + `trace.lastObservation`      | `ToolExchanger` (thread-safe)                     |   |
