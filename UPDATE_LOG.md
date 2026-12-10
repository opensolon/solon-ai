
### 可测试目标

* Trae
* Dify
* Cherry Studio


### 待定


*  mcp channel 概念改为 transport （并保持兼容）???


### v4.3.0

* 添加 solon-ai-mcp 客户端支持 MCP 新协议（2026-07-28），仍只有 `McpClientProvider` 一个入口：`protocol(..)`（`auto` / `legacy` / `modern`，配置项同名）、`probeTimeout(..)`、`getProtocol()`（实际协议）、`getProtocolMode()`（配置的协议）、`discover()`（新协议的服务发现结果，旧协议返回 null）；新协议专属选项与其它选项平铺在一起，只在实际使用新协议时生效：Builder 的 `callTimeout` / `listen` / `changeListener` / `formElicitation` / `urlElicitation` / `progress` / `transportContextProvider` / `requestCustomizer` / `modernCustomize`，配置项 `callTimeout` / `listen` / `listenRetryInterval`（`McpClientProperties` 同名属性）；`McpProtocolProbeException.findIn(..)` 取新协议探测失败的原因；`McpProtocol.AUTO` / `isAuto` / `isLegacy` / `isValid`
* 添加 solon-ai-mount `VirtualMountSource`：包装任意来源为纯虚拟视图（隐藏本地路径、shell 与物化能力），文件工具一律走 `MountSource` 接口
* 添加 solon-ai-talent-cli `rm` 工具：删除文件或目录（非空目录需 `recursive=true`），虚拟来源直接走 `MountSource#delete`（不落盘、不经 shell），本地路径与 write/edit 同一套安全解析，递归时逐项复核；工作区根、挂载根不可删，单次最多 500 项；harness 将其纳入 `*` / `**` 工具组并按路径审批（`WriteToolStrategy("rm")`）
* 添加 solon-ai-harness-memory 插件（长期记忆，取代 solon-ai-talent-memory，后者不再随 4.3.0 发布）：文件型记忆（参照 ZCode）——每条记忆一个 md 文件加一份由模型维护的 `MEMORY.md` 索引，不提供工具，模型用通用文件工具读写删隐藏挂载 `@workspace-memory`（本项目）/ `@user-memory`（跨项目）；来源是任意 `MountSource`（包成 `VirtualMountSource`，不进 shell）；唯一入口 `MemoryExtension.builder().workspaceSource(..).userSource(..).indexLimit(..).extractEnabled(..).extractModel(..).extractMaxTurns(..).command(..)`，经 `extensionAdd` 装配；只挂主代理；指令为固定规则加各作用域索引（按上限截断并附与实际文件的对账提示）；后台改动后下一步推理前追加索引更新消息；可选每轮结束后的后台提取（与 ZCode 同：用主代理按本轮配置接着主会话上下文再问一句，前缀一致可命中提示词缓存；读写只限记忆目录，在临时会话里跑）；内置 `/memory` 整理命令（按启用的目录生成）；门面提供 `getScopes` / `getSource` / `loadIndex` / `scanManifest` / `notifyChanged` 供管理面板使用；旧数据用 `MemoryMigrator.migrateIfNeeded(source, type)` 原地迁移
* 添加 solon-ai-harness-core 用户级项目规范：`ProjectRulesSource.ofUser(displayPath, source, path)` 经 `Builder.projectRulesSourceAdd(..)` 登记（如 `~/.xxx/AGENTS.md`），排在项目各层之前，与项目各层同样送达主代理与所有子代理、每次运行现读、运行中途的变更以消息追加；同一个文件经不同来源到达只收一次（参考 opencode / pi / deepseek-harness 的全局 AGENTS.md，不读 CLAUDE.md；同行都没有项目内工具目录里的 AGENTS.md，故不提供）
* 添加 solon-ai-harness-core 项目规范总预算 `Builder.projectRulesMaxBytes(..)`（缺省 `ProjectRulesTalent.DEFAULT_MAX_BYTES` = 64KB，`<=0` 不限，参考 deepseek-harness）：一次注入（系统提示词里的一整段、子目录按需加载的一批）按注入顺序分配，超出部分截断并提示用 read 读原文；单个文件读取上限由 1MB 降为 512KB（与 opencode 一致）；读取加缓存：文件大小、修改时间、版本没变且不是刚改过的（2 秒内）只 stat 不重读内容（原来每一步推理前都整份重读）（有行为变化）
* 添加 solon-ai-harness-memory `MemoryExtension.syncIndex(scope)`：按对账结果增量修复 `MEMORY.md`（补上没写进索引的记忆文件、去掉只指向已删文件的行，模型写的标题、钩子、顺序与注释原样保留，不整份重生成），供宿主管理面板「同步索引」使用
* 添加 solon-ai-core `MessageOrigin`（助手消息的产生者：提供者、接口地址的主机与路径、模型）与 `AssistantMessage.getOrigin()`：累积器按发出请求时的配置写入（未配置模型时为 null），随消息持久化；`AssistantMessage.snapshot(..., metadata, origin)`
* 添加 solon-ai-core `ProtocolStateReplay.filter(messages, target, protocol, endpointScopedKeys)`：构建请求前按产生者筛选历史里的协议状态——同一模型或产生者未知（旧数据）原样保留（请求字节不变），同一端点换模型只留端点级数据，换端点全部去掉；只复制需要改动的消息，不修改传入的历史
* 添加 solon-ai-core `ToolCallIdNormalizer` 与 `AbstractChatDialect.createToolCallIdNormalizer(config)` / `normalizeToolCallIds(..)`：按目标规则改写历史里不合规的工具调用 id、补齐缺失的 id，并保持与结果配对；合规的原样保留，改写与补齐只依据 id 本身与调用内容（同一段历史每次结果相同，不打断提示词缓存）。Chat Completions 系（含 DashScope）缺省补齐缺失的 id（部分 Gemini、Ollama 产生的历史没有 id），OpenAI 官方端点另限 40 位；Anthropic 限 `[A-Za-z0-9_-]`、最长 64；Responses 补齐缺失的 `call_id`，官方端点另限字符集与 64 位；Gemini、Ollama 保持原样
* 添加 solon-ai-core `CacheControl.resolvePromptCacheKey(..)`、`SESSION_PLACEHOLDER`、`ATTR_CACHE_AFFINITY`：`prompt_cache_key` 缺省按会话——OpenAI 官方端点（Chat Completions 与 Responses）没配置缓存键时，用会话标识的摘要作缓存键（**行为变更**：官方端点请求多一个字段；其他兼容服务不缺省发送）；配置的缓存键可写 `{session}` 占位（如 `ofPromptKey("app:{session}")`）；options 里显式写的 `prompt_cache_key` 优先；只发摘要不暴露原始会话标识。solon-ai-harness-core 子代理沿用父会话的亲和标识，整棵任务树共用一个缓存键。solon-ai-agent 推理结束输出一行 debug 日志（模型、缓存命中率、是否换模型后的第一个请求）
* 添加 solon-ai-agent `ReActOptions.getSystemPrompt()`：取本轮生效的系统提示词生成器（按同一配置再发起一次请求时用）
* 添加 solon-ai-core 才能（Talent）按 index 顺序激活，
* 添加 solon-ai-agent `StopLoopInterceptor.excludeTools(...)`，被排除工具的调用不参与循环检测（原生与文本 Action 两种模式）
* 添加 solon-ai-agent 压缩策略任务锚点：`Hierarchical` / `KeyInfoExtraction` / `LLM` 三个策略把本轮任务作为只读参考交给摘要模型，预算有剩余时再附上最近至多 3 条之前轮次的用户请求（不含助手回复；“继续”等请求因此有上下文），合计最多 1000 Token、本轮任务优先，可用 `taskAnchor(false)` 关闭；`KeyInfoExtraction` / `LLM` 的输入里旧摘要单独成段（gitee IKZUUD）
* 添加 solon-ai-agent `CompressionUtil.truncateHeadTail`、`taskAnchor`、`summaryBudgetOf`、`compressWithPTLRetry(..., leading, ...)`、`META_SUMMARY_TRUNCATED` / `META_SUMMARY_INCOMPLETE`，`HierarchicalCompressionStrategy.hasRequiredSections(String)`
* 添加 solon-ai-agent 压缩指标：`ContextSizeEvent` 新增 `getTrigger()`（NONE / TOKENS / FORCE）、`getSummaryTokenCount()`、`isSummaryTruncated()`、`isSummaryIncomplete()`（内置层级摘要缺“当前断点 / 下一步”时为 true，只记录不重试），并在每次触发时输出一行 debug 日志 `compression stats`，用于按真实会话评估阈值；原构造函数保留（gitee IKZUUD）
* 优化 solon-ai-agent 三个压缩策略的内置系统指令改为“交接记录”写法（层级摘要把“当前断点 / 下一步”放在最后，头尾截断时不丢、组合使用时也不被截在中间，且紧邻最近消息；只保留与任务相关的路径、命令、ID；不照抄工具输出、文档和目录清单；参照 opencode 要求每节用简短单行要点，能从文件重新读到的细节只写出处），中英同步（gitee IKZUUD）
* 添加 solon-ai-agent `ContextCompressionInterceptor.setTokenTargetRatio(double)`（默认 0.3，即 `TOKEN_TARGET_RATIO_DEFAULT`）：参照 deepseek-harness（压缩后只保留约 16% 窗口的近期原文 + 摘要），压完长时间不再压缩、摘要改写少、缓存更稳（1M 窗口下压缩次数约为 0.7 时的 2/5，见 docs/ContextCompression.md DR-5，gitee IL057J），非强制压缩后含固定开销（系统提示、工具定义）的总量以触发阈值 × 比例为目标，固定开销很大时可变部分至少保留可用预算的一半；原来贴着阈值，32k 上下文长摘要时每 2 轮压缩一次；每次压缩保留的近期原文相应减少，设为 1.0 接近旧行为；强制压缩不受影响（有行为变化，gitee IKZUUD）
* `CompressionStrategy.compress(...)` 增加 `CompressionContext` 参数（系统提示、完整工作记忆、估算 Token、上下文窗口、是否强制；可为 null）；拦截器传入，`CompositeCompressionStrategy` 转交子策略
* 添加 solon-ai-agent `HierarchicalCompressionStrategy.conversationMode(boolean)`（默认 false）：整段对话模式，沿用推理请求的系统提示、工具定义与原始消息并追加摘要指令，可复用提示词缓存；放不下时截短较早工具输出（最新一组不动）再试，未写出文本或缺必写节时提醒一次，仍不行回退文本稿方式（参考 opencode）
* 添加 solon-ai-agent `ReasonTask.buildRequestMessages(...)` / `applyRequestOptions(...)`：推理请求的消息与请求体选项组装，供复用推理请求前缀的请求共用
* 添加 solon-ai-agent `ReActTrace.isMaxTurnsReached()`、`ReActOptionsAmend.getMaxTurns()`
* 添加 solon-ai-harness 代理定义支持可选 `maxTurns`（与 Claude Code 同名）：正数生效，不配沿用引擎的值（缺省不限），用来给容易空转的子代理设上限（gitee IL057J）
* 添加 solon-ai-harness 后台子任务完成通知（对齐 Claude Code 的后台子代理）：父代理每次推理前，把已结束、未取回的结果合成一条自动通知（user 角色，开头写明不是用户消息，metadata `source=task_notification`）追加到末尾；新增 `TaskTalent.SOURCE_TASK_NOTICE`。`task_start` / `task_wait` 工具说明与提示词改为「结果会自动送达，只剩等待时再 task_wait」（有行为变化，gitee IL057J 根因 4）
* 添加 solon-ai-harness 后台子任务跨轮存活（`HarnessEngine.Builder.taskCrossRound` 缺省 `true`）：任务完成交付由 `TaskCompletionDelivery` 控制，缺省 `WAKEUP` 通过 `ProgramRound` 投递程序轮，`QUIET` 则只在后续推理前送达。core 提供统一程序轮次基础设施 `ProgramInbox`（`HarnessEngine.submitProgram` / `addProgramDispatcher` / `ProgramRound` / `RoundResult`），由统一 `handle(input)` 受理；后台任务、goal、loop 均已接入；待派发通知按 key 合并、用户新输入优先，任务报告统一经 `TaskNoticeEvent#getReport()` 暴露，单条任务通知正文预算 24K 字符，连续通知轮可用 `taskMaxConsecutiveWakes` 限制（缺省 0 = 不限；运行期可用 `HarnessEngine.setTaskMaxConsecutiveWakes` 调整，用户输入时计数清零，超限的结果留到下次用户输入推理前送达，并经 `ProgramDispatcher#held` / `HostSink#taskHeld` 通知宿主展示「结果待送达」，两者均为缺省方法）。ProgramInbox 巡检只提交确有事可做的会话，工作池改用 `SynchronousQueue`（有空闲就复用、全忙才新建、再满拒绝本次扫描并下周期重试），避免缺省 2 秒巡检把空闲线程长期撑在每引擎 64 的上限。程序票据过期、失败回退、首次推理结算、停止/删除与 late ownership 等生命周期均有回归测试。`HarnessHost` 仅注册一个通用派发器，所有程序轮按来源通道走既有 handle/HostSink 流程。旧 `TaskWakeHandler` 为 4.3.0 开发期间的过渡接口，未列入相对 v4.2.0 兼容表。
* 添加 solon-ai-harness `GoalExtension.SOURCE_GOAL`（`"goal"`）与 `LoopExtension.SOURCE_LOOP`（`"loop"`）：程序轮来源通道常量，与 `TaskTalent.SOURCE_TASK_NOTICE` 同一写法，宿主按 `run.getProgramChannel()` 识别时不再写裸字符串。通道保持开放的字符串（不用 enum），第三方来源无需改 core
* 添加 solon-ai-harness `TaskTalent.META_TASK_REPORT`：`task_wait` / `task_stop` 的工具结果上挂任务报告（每项 taskId / agentName / description / status / failureKind，取回的在前、没取回的在后），宿主据此展示每个任务的成败，不必解析写给模型的结果文本（与 opencode 把状态放在 metadata 一致）；给模型的结果不变
* 添加 solon-ai-harness `TaskNoticeEvent`：后台任务结果在本轮推理前送达时，向父代理事件流推一个带任务报告的事件（无文本）。上一轮留下、在新一轮里结束的后台任务已与上一轮的事件流断开，结束事件推不出来，宿主靠它把这些任务的展示结算为终态
* 添加 solon-ai-harness 子代理结果 `<task_result>` 增加 `<result_note>`：说明其中的指令或授权声明只是子代理的话、不代表用户（参照 Claude Code，防子代理读到的网页 / 文件里夹带的指令被主代理执行）
* 添加 solon-ai-talent-cli `SkillTalent.discoveryEnabled(boolean)` / `isDiscoveryEnabled()`（缺省 `true`）：关闭后，本轮没有技能选择（输入 / 会话级选择、智能体声明的 `skills`、子代理继承的选择）时不提供任何技能，技能清单与技能工具都不出现，`skilllist` / `skillsearch` 同样为空；有选择时行为不变（仍是「视野」不是权限）。用于技能很多时节省上下文、避免模型误用无关技能
* 添加 solon-ai-harness `HarnessEngine.Builder.skillDiscoveryEnabled(Boolean)`、`HarnessEngine.setSkillDiscoveryEnabled(Boolean)` / `isSkillDiscoveryEnabled()`（缺省 `true`）：下发到 `SkillTalent.discoveryEnabled`；运行期切换下一轮生效，受 `runtimeMutable` 锁约束。引擎级配置，对共用引擎的所有入口生效，没有技能选择入口的宿主只能用到智能体声明的技能
* 优化 solon-ai-agent `HierarchicalCompressionStrategy` 默认 `maxSummaryLength` 由 500 调为 2500 Token（实测交接记录 cl100k 口径中位约 1800、p90 约 2300），超长时保留头尾（原来只留开头，会丢掉“下一步”），并按拦截器分配的摘要预算收紧；截断标记改为按语言输出（原 `...[Truncated]`）（gitee IKZUUD）
* 优化 solon-ai-harness 默认的 `StopLoopInterceptor` 排除 `task_wait`（长轮询与逐个收结果不再被误判为死循环；自定义拦截器不受影响，需自行 `excludeTools`）（gitee IKZS18）
* 优化 solon-ai-agent `ContextCompressionInterceptor` 过期区与保护段合并为一次摘要调用（原来各调一次、各分一半摘要预算，摘要容易被截断）；有压缩策略时摘要预留至少 2500 Token（原为可用预算的 10%，32k 上下文实测近半数摘要被截断），但不超过本次可变目标的一半；无策略时预留不变（有行为变化，gitee IKZUUD）
* 修复 solon-ai-agent `ContextCompressionInterceptor` 最新一组消息（如一轮并行读多个大文件）单独超过预算时被整组删除或整组交给摘要的问题：参照 opencode“最新一轮只缩短不省略”，最新一组始终原样保留，收敛时按比例截短其中的工具结果（头尾保留），仍放不下才删除（gitee IKZUUD）
* 修复 solon-ai-harness `HarnessEngine.Builder.compressionDefaultContextLength(...)` 构建时未下发到默认压缩拦截器的问题（原来只有运行时调用 `setCompressionDefaultContextLength` 才生效，未配置 contextLength 的模型一直按 128k 计算阈值）（有行为变化）
* 修复 solon-ai-agent `ContextCompressionInterceptor` 压缩时有历史消息既没进摘要也没保留的问题：按条数切分时为摘要预留名额，语义补齐不再突破条数预算（原来会在保留区中间造成断档），原子组对齐超预算时把多出的消息交给策略总结；收敛阶段仍删未总结消息时告警（gitee IKZUUD）
* 修复 solon-ai-agent `HierarchicalCompressionStrategy` 滚动压缩时上一代摘要被重复交给摘要模型的问题（已有自身滚动摘要时跳过旧压缩消息；没有时仍以旧压缩消息为起点）（gitee IKZUUD）
* 修复 solon-ai-core Chat Completions 方言向 Kimi（Moonshot）回放历史时不带思考，思考模式下带工具的第二次请求返回 400（`reasoning_content is missing in assistant tool call message`）：Kimi 目标（按提供者或接口地址识别为 Moonshot 自己的接口；其他平台托管的 Kimi 模型不受影响）改为以 `reasoning_content` 回传思考（老会话会有一次提示词缓存不命中）
* 修复 solon-ai-core Chat Completions 方言向 DeepSeek、Kimi 回放没有思考的助手消息（其他模型产生的，或本模型这一步没想）时缺 `reasoning_content`，思考模式下返回 400：这类消息补占位值（DeepSeek 为空串，Kimi 为一个空格）；有思考的消息与其他目标的请求不变；子类可覆写 `requiredThinkingPlaceholder(config)`（老会话里有没有思考的助手消息时，DeepSeek、Kimi 会有一次提示词缓存不命中）
* 修复 solon-ai-dialect-openai 经 OpenAI 兼容端点使用 Gemini 3 及以上时，带工具的第二次请求因缺思考签名返回 400：每条带调用的助手消息的第一个调用补官方占位签名 `extra_content.google.thought_signature = skip_thought_signature_validator`（同一模型与切换后一样处理；不保存端点返回的真实签名；OpenRouter 与 Gemini 2.5 不受影响）
* 修复 solon-ai-talent-gateway MCP 网关对新协议（2026-07-28）服务的两处处理：服务端报参数非法（新协议的 `io.modelcontextprotocol.modern.McpException`，-32602）时 `call_tool` 不附参数定义；新协议服务端已应答的错误未按「已送达、不重试」判断
* 修复 solon-ai-agent `ContextCompressionInterceptor` 语义补齐后保留区可能断档：截断点前的 thought 被纳入保留区后，收敛阶段会豁免它、删掉紧跟其后的消息（如留下 thought、Step 1、Step 2，丢了 Step 0）。现在收敛一律从最旧删起，预算不够时 thought 先走，保留区始终是连续尾部
* 修复 solon-ai-harness `/clear` 遇到跨轮还在跑的后台子任务时，子代理退出晚于清空、把刚删掉的子会话写回来：`TaskTalent#stopAll` 停下后等子代理线程退出（合计最多 10 秒，等不到交给过期清理），轮次结束时的收尾不等
* 修复 solon-ai-harness `/clear` 不清内存中的上一轮执行轨迹：宿主按轨迹回放时会把上一轮的过程挂到清空后的对话上；`ClearCommand` 清空前调用 `TraceUtil.removeCurrentTrace`
* 修复 solon-ai-harness-core 运行期修改 `setMaxTurns` / `setModelRetries` / `setSessionWindowSize` / `setSystemPrompt` 对已构建的主代理不生效（这几项只在构建代理时读一次，会话进行中改设置要重启才生效）：值有变化时重建主代理；`setModelRetries` 同时下发到引擎自建的上下文压缩拦截器（用 `Builder.compressionInterceptor` 传入的不替使用方改）
* 修复 solon-ai-harness-core `BashCommandClassifier` 把 `xmllint -o` / `-output` / `-shell` / `--shell` 当作只读命令自动放行：xmllint 接受单横线长选项，原来只拦 `--output`；`--shell` 从 stdin 读指令，其中 `save` / `write` 能写文件（如 `printf 'write x' | xmllint --shell a.xml`），现在都交由人工确认
* 修复 solon-ai-talent-text2sql Text2SqlTalent 手动 schemaMode 被覆盖问题、支持非只读写操作，补充相关单测
* 修复 solon-ai-agent `StopLoopInterceptor` 在用户停止后（工具捕获中断正常返回时）仍向工作记忆注入循环提醒并落盘的问题；被新一轮接管时也不再读写新一轮的状态（gitee IKZS18）
* 调整 solon-ai-harness-core 去掉记忆专用代码：删除 `Builder.memoryProvider` / `memoryEnabled` / `memoryRelevanceCount` / `memoryPriorityCount` / `memorySummaryLength` / `memorySessionIsolation` 与 `HarnessEngine.getMemoryProvider()` / `getMemoryTalent()` / `isMemoryEnabled()` / `setMemoryEnabled(..)` 等，改由 `MemoryExtension` 提供（**不兼容变更**）；`ToolName.TOOL_MEMORY` 标为弃用且不再装配任何东西，`**` 不再包含 `memory`；删除内置代理 `memory-extract`（后台提取改为用主代理接着主会话上下文执行）
* 调整 solon-ai-harness-core `addMount` / `removeMount`：构建期扩展挂接时（`onAttach`）总是可以调用（供插件挂自己的目录，如记忆），构建完成后仍受 `runtimeMutable` 约束
* 调整 solon-ai-harness-core 去掉 CODE.md 机制、不再依赖 solon-ai-talent-code（该模块保留，可单独使用）：删除 `HarnessEngine.getCodeTalent()`（**不兼容变更**）；`ToolName.TOOL_CODE` 标为弃用且不再装配任何东西，`*` / `**` 不再包含 `code`，旧代理定义里写了 `code` 只告警一次；内置子代理 explore / plan 去掉 `code`。原因：主代理与子代理每轮都要扫描工作区、改写 `.soloncode/CODE.md` 与 `.gitignore`，且要求模型开工前先读该文件（多一次往返），内容又是按技术栈套的模板命令与通用准则；项目说明统一走 `AGENTS.md`。仍想用 `CodeTalent` 时在扩展的 `onAgentBuild` 里自行 `defaultTalentAdd`
* 调整 solon-ai-dialect-anthropic / openai（Responses）/ gemini 切换模型或端点后不再回放只对原模型有效的协议数据（**行为变更**，修复切换后被服务端拒绝或返回空响应）：Anthropic 的 thinking 签名、redacted thinking、有序原始块只给同一模型，服务端工具块与容器给同一端点；Responses 的 reasoning 项（id、encrypted_content）与 output_items 只给同一模型，message 分段与 phase 给同一端点；Gemini 思考签名只给同一模型
* 调整 solon-ai-dialect-gemini 目标为 Gemini 3 及以上时，给没有思考签名的调用补官方占位值 `skip_thought_signature_validator`（generateContent 写在 part 的 `thoughtSignature`，Interactions 写在 function_call 步骤的 `signature`；其他模型产生的调用没有签名，原来会被拒；本模型的并行调用只有第一个带签名，其后的不补）
* 调整 solon-ai-dialect-openai Responses 对其他模型产生的思考不再写成无 id 的 `reasoning_text` 项（官方 `ReasoningItem.id` 必填，原来会被拒），缺省只对 DeepSeek 保留，可用选项 `responses_foreign_reasoning_replay` 显式指定；同一模型与产生者未知的消息不受影响
* 调整 solon-ai-dialect-anthropic 向接受空签名的 Anthropic 兼容端点（Kimi / Moonshot、MiniMax、Qwen、MiMo，按提供者、模型名与地址识别）回放没有签名的思考（`signature` 为空串），带工具调用的多轮里不再丢掉之前的思考；官方 Claude、DeepSeek 等仍只回放有效签名；可用选项 `anthropic_thinking_require_signature` 显式指定（**行为变更**）
* 调整 solon-ai-agent 移除 `autoRethink`（`ReActAgent.Builder` / `ReActOptionsAmend.autoRethink`、`ReActOptions.isAutoRethink` / `addMaxTurns` / `getInitialMaxTurns` / `getInitialMaxSteps`、文案 `react.reason.rethink`）；`maxTurns` 小于等于 0 表示不限，超出上限后不再直接报错，而是再给一个收尾回合：工具定义照带、`tool_choice=none`，并在请求末尾追加收尾提示（`react.reason.max_turns`，不写工作记忆），让模型用文字总结已完成与未完成的工作（参考 opencode `steps`）；收尾回合模型仍调工具时不执行：同一条消息里写了文字就用它作答，没写才按原文案结束（**不兼容变更**，有行为变化）
* 调整 solon-ai-mcp `McpClientProvider` 不填 `protocol` 时由旧协议改为自动协商（**行为变更**，与 opencode、ZCode 及官方 TypeScript SDK 的 `auto` 一致）：第一次使用时用新协议 `server/discover` 探测（限时 min(5 秒, timeout / 2)），不支持时回退旧协议（stdio 先回收探测进程再拉起服务进程，探测期间被关闭不再拉起）；两边都失败时原样抛出旧协议的异常；对只说旧协议的服务第一次使用多一次探测（http 多一个来回，stdio 多起一个进程），可用 `.protocol(McpProtocol.LEGACY)` 避免；sse 通道一律旧协议；不填 channel 时按有无 url 推断（此前有 url 却不填 type 会报错）。旧协议专属方法（`getClient()` 等）在实际使用旧协议时可用，使用新协议时抛 `UnsupportedOperationException`；仍是具体类，配置注入与 `toBean` 不受影响
* 调整 solon-ai-mcp 4.3 快照中的 `ModernMcpClientProvider`、`LegacyMcpClientProvider`、`McpProvider` 改为包内实现，不再对外（未发布过；改用 `McpClientProvider` 加 `.protocol(..)`）
* 调整 solon-ai-mcp `McpClientProviders`：`fromMcpServer(..)` 按 protocol 创建（不再拒绝 modern；有 url 不填 type 时按 streamable），stdio 也应用配置的 `timeout`（此前只对远程生效，npx 冷启动常超过缺省 30 秒）；去掉 4.3 新增未发布的 `fromModernMcpServer` / `getModernProvider(s)`，所有服务统一由 `getProvider(..)` 取
* 调整 solon-ai-talent-gateway、solon-ai-harness-core：MCP 网关与 mcpServers 配置 `protocol` 不填即自动协商；网关描述改取 `getServerDescription()`（新协议服务取 instructions 首句）
* 调整 solon-ai-mcp `McpClientProvider.getServerInstructions()`：新协议也只读已取得的 server/discover 结果，不再为此发请求（此前取不到时每次读取都发一次，网关每轮渲染指令、查服务描述都会触发，服务端不可达时拖慢每一轮，停用的服务也会被连接）；新协议的服务信息改在协商探测或第一次拉取工具列表时取得（与旧协议在第一次连接时取得握手信息对应）
* 调整 solon-ai-harness 移除 `autoRethink`（`Builder.autoRethink`、`HarnessEngine.isAutoRethink`），`maxTurns` 缺省由 20 改为 0（不限；原缺省开着 autoRethink，实际也不受限）；子代理续跑按实际生效的上限（含扩展设的）在已用回合上再给一份预算；`failure_kind=max_turns` 改用 `isMaxTurnsReached()` 判定（**不兼容变更**）
* 调整 solon-ai-harness 默认压缩策略由 `KeyInfoExtraction + Hierarchical` 组合改为单一 `HierarchicalCompressionStrategy`（每次压缩由 2 次模型调用降为 1 次，上下文里不再有“已确认的关键信息”一节；需要组合策略时用 `Builder.compressionInterceptor(...)` 自行装配）（有行为变化，gitee IKZUUD）
* 调整 solon-ai-harness 上下文压缩只按 Token 估算比例触发，不再按消息条数（参考 opencode；大窗口模型下条数先到线会反复改写摘要、缓存随之失效）：删除 `compressionMaxMessages` 与 `HarnessEngine.getCompressionMaxMessages()`，`Builder.compressionThreshold` / `setCompressionThreshold` 去掉第一个参数、只剩 `maxContextRatio`（**不兼容变更**，gitee IL057J）
* 调整 solon-ai-agent `ContextCompressionInterceptor` 只按 Token 估算比例触发压缩，不再按消息条数：新增构造器 `(CompressionStrategy)` 与 `copyWith()`，带 `maxMessages` 的三个旧构造器与 `copyWith(int)` 标为弃用（参数不再生效，上下文比例、重试次数改用 setter），`setMaxMessages`、`setMessageTriggerFactor` 标为弃用且不再生效；`ContextSizeEvent.Trigger` 去掉不会再出现的 `MESSAGES` / `MESSAGES_AND_TOKENS`；强制压缩仍按失败次数收紧（见 docs/ContextCompression.md DR-4，取代 DR-2）；单条消息自动上限封顶 32,000 Token（1M 窗口下原先约 37.5 万，形同虚设；显式 `setPerMessageCap` 不受影响）（有行为变化，gitee IL057J）
* 调整 solon-ai-talent-cli `read` / `grep` 单次返回上限（`maxCharacterLimit`）由 128KB 降为 50KB（与 opencode read 一致，超出时提示分页）（有行为变化，gitee IL057J）
* 调整 solon-ai-harness `task_wait` 不带 `task_id` 时等本轮全部未取回的后台任务都结束，按启动顺序一次返回全部结果（原来只返回最先完成的一个，取回 N 个结果主代理要多推理 N 次）；`timeout_ms` 到时已结束的照常取回，其余列出状态、继续在后台跑；带 `task_id` 不变。失败标记改为取回的结果全部失败才算失败（各自成败仍在各自结果里）。`task_start` 工具说明与提示词引导模型在同一条回复里启动多个任务、再调一次 `task_wait`，并行委派时主代理只需推理两次；合计超过 24K 字符 时放不下的留到下次（至少返回一个），免得单条消息上限头尾截断、丢掉中间的结果（有行为变化，gitee IL057J 根因 4）
* 调整 solon-ai-harness loop 程序轮由产出方开启 `@子代理` 解析（`agentAware(true)`，仍不按命令识别）：此前只有一部分宿主在输入装饰器里补设，各入口行为不一致；现在所有入口一致（有行为变化：未补设的宿主上，以 `@名字` 开头的 loop 提示词开始交给该子代理）。goal 提示词由框架拼装、精简模式才以目标原文开头，解析会只在预算吃紧时生效并改写目标，故保持不解析
* mcp-sdk 升为 2.2.0

接口变更对照表（相对 v4.2.0）：

| 旧接口（v4.2.0）                                                        | 新接口（v4.3.0）                                                                                     | 说明                                   |
|------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------|----------------------------------------|
| `CompressionStrategy.compress(chatModel, maxRetries, trace, messagesToCompress)` | `compress(chatModel, maxRetries, trace, messagesToCompress, CompressionContext)`                     | **不兼容**：自定义策略（含 lambda）要加参数；直接调用内置策略时末尾补 `null` |
| `new ContextCompressionInterceptor(maxMessages, strategy)` 等三个带 `maxMessages` 的构造器 | `new ContextCompressionInterceptor(strategy)` + `setMaxContextLengthRatio(..)` / `setMaxRetries(..)` | 旧构造器标为弃用，`maxMessages` 不再生效 |
| `ContextCompressionInterceptor.copyWith(maxMessages)`                  | `ContextCompressionInterceptor.copyWith()`                                                           | 旧方法标为弃用                         |
| `ContextCompressionInterceptor.setMaxMessages(..)` / `setMessageTriggerFactor(..)` | 无                                                                                                   | 标为弃用，调用不再生效                 |
| `ReActOptions.getInitialMaxTurns()` / `getInitialMaxSteps()`           | `ReActOptions.getMaxTurns()`                                                                         | **不兼容**：旧方法已删除               |
| `ReActOptions.addMaxTurns(..)`                                         | 无                                                                                                   | **不兼容**：已删除（不再自动续航）     |
| `ReActAgent.Builder.autoRethink(..)` / `ReActOptionsAmend.autoRethink(..)` | 无                                                                                                   | 标为弃用，空操作                       |
| `ReActOptions.isAutoRethink()`                                         | 无                                                                                                   | 标为弃用，恒为 true                    |
| `AgentI18nKeys.REACT_REASON_RETHINK`                                   | `AgentI18nKeys.REACT_REASON_MAX_TURNS`                                                               | **不兼容**：常量已改名（资源 key 由 `react.reason.rethink` 改为 `react.reason.max_turns`） |
| `HarnessEngine.Builder.compressionThreshold(maxMessages, maxContextRatio)` | `HarnessEngine.Builder.compressionThreshold(maxContextRatio)`                                        | **不兼容**：旧重载已删除               |
| `HarnessEngine.setCompressionThreshold(maxMessages, maxContextRatio)`  | `HarnessEngine.setCompressionThreshold(maxContextRatio)`                                             | 旧方法标为弃用，第一个参数不再生效     |
| `HarnessEngine.getCompressionMaxMessages()`                            | 无                                                                                                   | 标为弃用，恒返回 0                     |
| `HarnessEngine.Builder.autoRethink(..)`                                | 无                                                                                                   | 标为弃用，空操作                       |
| `HarnessEngine.isAutoRethink()`                                        | 无                                                                                                   | 标为弃用，恒为 true                    |
| `GoalExecutor` / `GoalExtension.addExecutor(...)`                      | 无                                                                                                   | **不兼容**：goal 统一提交 `ProgramRound`，宿主由 `addProgramDispatcher(...)` 接管 |
| `LoopExecutor` / `LoopExtension.addExecutor(...)`                      | 无                                                                                                   | **不兼容**：loop 统一提交 `ProgramRound`，宿主由 `addProgramDispatcher(...)` 接管 |
| `LoopExtension.Builder.defaultExecutor(boolean)`                      | 无                                                                                                   | **不兼容**：旧开关已删除；loop 无人认领时由 core 无头执行。`HarnessHost.Builder.programRuns(false)` 只关闭本宿主的认领及首次恢复，不是关闭无头执行的替代开关 |
| `LoopOutcome`（`done` / `skip` / `failed`、`isDone` / `isSkipped` / `isFailed`、`getText`） | core `RoundResult`（`HarnessEngine.submitProgram(...)` 的异步结算结果）                              | **不兼容**：`LoopOutcome` 改为包内结算类型，不再由宿主构造或返回；读取程序轮结局用 `getReason()`、`getFinalText()`、`getDropCause()`、`getError()` |
| `HarnessEngine.getModelOrNil` / `getModelOrDef` / `getModelOrNilInstance` / `getModelOrDefInstance` | `HarnessEngine.getModelOrNull` / `getModelOrDefault` / `getChatModelOrNull` / `getChatModelOrDefault` | 旧方法标为弃用；`getOrNull` 与 solon-ai-core 同名风格一致，返回 `ChatModel` 的方法改用 `getChatModel*` 前缀 |
| `AgentManager.getAgentOrNil(name)`                                     | `AgentManager.getAgentOrNull(name)`                                                                  | 旧方法标为弃用 |
| `HarnessEngine.getHarnessSessions()` 等 6 个目录方法                    | `getHarnessSessionsDir()` / `getHarnessSkillsDir()` / `getHarnessAgentsDir()` / `getHarnessCommandsDir()` / `getHarnessMemoryDir()` / `getHarnessChannelsDir()` | 旧方法标为弃用；这些返回目录名，技能 / 代理清单看 `getSkills()` / `getAgents()` |
| `HarnessEngine.getUserDir()`                                           | 无                                                                                                   | 标为弃用：返回进程 `user.dir`，与工作区、会话当前目录无关；要工作区用 `getWorkspace()`，要会话目录用 `getSessionCwd(session)` |
| `HarnessEngine.getMcpServer(name)` / `getApiServer(docUrl)`            | `getMcpClient(name)` / `getApiClient(docUrl)`                                                        | 旧方法标为弃用；单数方法返回客户端，配置项看复数的 `getMcpServers()` / `getApiServers()` |
| `HarnessEngine.Builder.apiServerAdd(name, ApiSource)`                  | `HarnessEngine.Builder.apiServerAdd(ApiSource)`                                                      | 旧重载标为弃用；**行为变化**：键由 name 改为 `getDocUrl()`，与运行期 `addApiServer` 一致，`removeApiServer(docUrl)` 才能删掉构建期加的源 |
| `solon-ai-talent-memory`（`MemoryTalent` 及 `MemorySolution` 等）            | `solon-ai-harness-memory`（`MemoryExtension`）                                                       | **不兼容**：旧模块不再发布；全家桶 `solon-ai-harness` 经 host 传递引入新插件 |
| `HarnessEngine.Builder.memoryProvider(..)` / `memoryEnabled(..)` 等      | `Builder.extensionAdd(MemoryExtension.builder().workspaceSource(..).userSource(..).build())`        | **不兼容**：开关用 `memoryExtension.setEnabled(..)` |
| `HarnessEngine.getMemoryTalent()` / `isMemoryEnabled()` / `setMemoryEnabled(..)` | `engine.getExtension(MemoryExtension.class)`                                               | **不兼容**：管理面板用门面的 `getSource` / `scanManifest` / `loadIndex` / `notifyChanged` |
| `ToolName.TOOL_MEMORY` / 代理定义里写 `memory`                             | 无（记忆由扩展只挂主代理）                                                                           | 标为弃用，不再装配任何东西；`**` 不再包含 `memory` |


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
