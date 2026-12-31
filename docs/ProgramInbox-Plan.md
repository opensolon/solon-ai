# 程序收件箱（Program Inbox）方案

> 状态：v4 主仓迁移已落地；M6、M7 子集已测，完整验收未结束。方案日期：2026-12-05；最近验收记录：2026-12-07。
> 范围：solon-ai-harness-core、solon-ai-harness-host、solon-ai-harness-goal、solon-ai-harness-loop，以及 soloncode 的 3 个 sink 和 2 个契约测试。
> 设计章节的示例保留为拟议稿；实际实现与测试状态以 §6 执行记录、§7 和附录 B 为准。
> v4 相对 v3 的变化：按 1.2 节的 16 个问题逐条修正（对照 deepseek-harness 的做法），修订记录见附录 C。

## 0. 结论与范围

- **目标**：去掉 `TaskWakeHandler`。后台任务通知、goal、loop 发起的轮次，统一投进会话的「程序收件箱」，最后都走 `handle(input)`，宿主按 `InputOutcome` 处理。宿主不用「插一脚」，也不用再调引擎的特殊方法。
- **借鉴**：deepseek-harness 的做法是「生产者只投递，驱动方负责开一轮」。第 1 节列出采纳与不采纳的部分，以及 v3 的问题在 deepseek 里是怎么处理的。
- **不动的部分**：steer（插话）不动；用户积压（queue 插件）不动。
- **背景**：现状是宿主要注册 3 套回调（`TaskTalent.addWakeHandler`、`GoalExtension.addExecutor`、`LoopExtension.addExecutor`），且唤醒回调里要切线程、同步等受理结果（最多 30 秒）、返回 true/false；任务通知那一轮 `run.isProgram()` 为 false，soloncode 三个 sink 各写了一份按来源通道的特判。对用户来说，`engine.getTaskTalent().addWakeHandler(...)` 也属于引擎的接口，统一入口 `handle` 被破坏。
- **和 deepseek 的根本差异**：deepseek 的驱动自己开轮、在推理前领取收件箱（claim at pre-step），输出走会话级订阅；我们的输出按请求处理（`handle` 返回 `InputOutcome`，宿主订阅流），开轮必须经宿主。所以我们多了一个「派发」环节（收件箱 → 宿主 → `handle`），v4 的大部分修正都是在补这个环节带来的窗口。
- **诚实边界**：本方案把 3 套业务回调收敛为 1 个基础设施派发器，但对「自己写宿主」的用户，并没有在字面上只剩 `handle`：仍需注册一次 `addProgramDispatcher`。只有使用 `HarnessHost` 时这一步完全隐藏。若要求所有宿主对外真的只有 `handle`，必须把输出从请求级改成会话级订阅，属于后续大版本设计，不是本方案能解决的。

### 0.1 已确认的产品决策

| # | 决策 | 方案中的落点 |
|---|---|---|
| DEC-1 | loop 找不到会话时直接跳过，不新建 | 3.6；保持和 goal 一致，避免后台定时任务悄悄创建会话 |
| DEC-2 | ProgramInbox 落地后 `GoalExecutor` / `LoopExecutor` 没有保留价值，连同 `addExecutor`、`defaultExecutor(boolean)` 直接删除 | 3.6、3.9；这是相对 v4.2.0 的不兼容变更，不做双路径兼容 |
| DEC-3 | `taskCrossRound` 缺省为 true | 3.5、3.8；后台任务生命周期不再由「有没有注册唤醒回调」隐式决定 |
| DEC-4 | 用户输入优先，不照搬 deepseek 的纯 FIFO | R1、I3；程序收件箱不参与用户受理的 `busyNow` |
| DEC-5 | loop 遇到会话忙时继续跳过，不排队 | 3.6；`WhenBusy.DROP`，保持现有行为 |

---

## 1. deepseek-harness 的做法

### 1.1 机制与采纳情况

| # | 机制 | 出处 | 我们怎么做 |
|---|---|---|---|
| D1 | 投递原语只有一个 `send(message, target, wakeup)`：`followup` 进下一轮并唤醒，`inject` 进下一步不唤醒 | `packages/core/agent-loop/src/agent.ts:168-187` | **采纳**。`ProgramInbox.offer` 相当于 followup；inject 继续用 TaskTalent 现有的推理前送达（TaskTalent.java:1042-1058） |
| D2 | **唤醒不丢**：驱动收尾阶段到达的唤醒先锁存（`wakeRequested`），收敛到空闲时补发；正在跑的驱动在每轮结束后自己看收件箱（`if (!this.inbox.hasPending) return false`） | agent.ts:232-254、271-284、415-420 | **采纳并加强**。所有触发点统一调幂等 `pump()`；另加低频巡检兜底（deepseek 自己在这里有一个没测到的窗口，见 R3、R7） |
| D3 | 领取发生在推理前（`preStep` 开头 `inbox.claim`），**`step/start` 才算结算**；之前失败就把领取的消息退回 next-turn 队首（`returnClaims`），被 clear 过的不退 | agent.ts:290、398-404；inbox.ts:105-112、164-180；测试 `inbox-settlement.spec.ts:136` | **采纳**。派发时领取，**首次推理开始才算结算**，之前结束（失败、停止、放弃）一律执行 `onReturned` 退回（R6） |
| D4 | 条目在推理前那一刻才校验，过期就拒掉（goal 校验 revision 和 round） | `goal-round-driver/src/index.ts:372-409` | **改为派发时渲染**：`Renderer` 返回 null 表示过期，直接丢弃 |
| D5 | tool-jobs 完成通知：`completionDelivery: quiet\|wakeup`；空闲才 followup，运行中一律 inject；`maxConsecutiveWakes` 在**领取到用户消息时**清零（插件通知被领取不清零）；用尽后降级为 inject；`job_output` 撤回未送达通知；`job_kill` 结束的不通知；拆除（teardown）产生的结果不通知 | `tool-jobs/src/index.ts:270-276、328、372-413、530-536` | **采纳**（3.5）；撤回改由「派发时渲染」天然实现 |
| D6 | 定时任务：同一任务执行完之前占一个位置（`executing`，到 `whenIdle` 才释放）；同一会话同时到期的合成一条；错过的触发只补最近一次 | `schedule/src/runtime.ts:238-246、385-420`；`domain.ts:87-93` | **采纳「同一任务最多一个在途」**；忙时语义保持我们现有的「跳过」（第 7 节 #5） |
| D7 | goal 只在「空闲且没有竞争输入」时预约；有别的输入进来就把自己标为过期；空闲时预约仍未开始就撤回并暂停 goal；预约前先等子代理树工作完成 | goal-round-driver index.ts:110-117、177-181、274-322 | **部分采纳**：保留现有 goal 调度器；goal 的投递改成「此刻能派就派，否则丢弃」（`WhenBusy.DROP`）；**新增：会话有后台任务在跑时 goal 跳过本轮**（R13） |
| D8 | 子代理结束：父代理空闲 followup、运行中 steer、正在关闭只 inject 不唤醒 | `subagent/src/manager.ts:1324-1346` | 和 D5 同口径；引擎关闭、会话删除期间不投递（R15） |
| D9 | 测试：可编排假模型 `ScriptedAdapter`；用假 agent 记录 followup / inject 测投递决策；从会话事件流断言最终效果；大量竞态用例（`cancel.spec.ts`、`loop.spec.ts`） | goal-round-driver.spec.ts:28-55；tool-jobs.spec.ts:100-192 | **采纳**，并移植关键竞态用例（4.4） |
| D10 | 基准按用户路径组织；每个样本全新进程、取 5 次中位数；预算写成常量，不允许环境变量覆盖；失败重跑一次 | `benchmarks/AGENTS.md` | **采纳测量协议**（5.3） |

**明确不采纳**：

- 用会话事件流做持久化收件箱：goal 和 loop 有自己的索引和重启恢复，任务结果本来就在内存里。deepseek 正常关闭时也会清空收件箱（`agent-loop/src/index.ts:508`），只有崩溃留下的条目能恢复，持久化收益有限。
- 纯 FIFO（用户输入排在已入队的插件消息后面，靠 goal 自己让路）：我们改为**用户优先**——程序收件箱不阻塞用户受理（R1）。
- 推理前 hook 链可以否决本步（pre-step waterfall）、maintenance 阶段、把 next-step 合并进收件箱。
- 输出改为会话级订阅：会推翻 4.2 已发布的 `InputOutcome.getRequest().stream()` 契约，属 4.3 级别改动。

### 1.2 v3 的问题与风险，以及 v4 的修正

逐条对照源码核实过。「deepseek 怎么做」一列给出依据，「v4 修正」是本文后续各节的改动。

| # | v3 的问题 | 后果 | deepseek 怎么做 | v4 修正（见） |
|---|---|---|---|---|
| R1 | 2 节把「程序收件箱非空」并进 `isIdle`，但没说受理判定是否也算它 | 若受理也算：用户输入会排到程序条目后面（goal 提示、任务通知先跑）；若不算：口径要写清 | 纯 FIFO，用户可能排在插件消息后；goal 靠 `competingQueued` 让路 | 受理判定 `busyNow`（SessionControl.java:259）**不算**程序收件箱，用户永远先受理；`isIdle` 只给 goal/loop 判断「此刻能否开新程序轮」用（2、3.3） |
| R2 | 任务通知的合并键也匹配**运行中**的条目 | `afterRun` 里 `endBackgroundTasks` 先于结算执行（AdmittedRequest.java:125-128），通知轮期间又完成的任务会被并进正在跑的那条，结果滞留到下一次用户输入 | 运行中完成的一律 inject；轮末 `hasPending` 仍有就由同一驱动再开一轮（agent.ts:415-420） | 合并只匹配**排队中**的条目（3.2） |
| R3 | 任务完成时按「会话忙不忙」决定投不投 | 完成线程看到「忙」后跳过，而 `afterRun` 的 `endRound` 又先于任务结束执行 → 谁都没投，结果滞留 | 运行中走 inject；但「轮已结束、驱动未回 idle」的微任务间隙里到达的 followup 会停放、不唤醒，且无测试覆盖（agent.ts:238-241、273） | 任务完成时**无条件投递**（只看 quiet/预算），忙不忙交给 `pump`；运行中被推理前送达取走的，派发时渲染为空自动丢弃（3.5） |
| R4 | `HOLD` 条目没人认领时留在队首 | 队首阻塞：同会话后面的 goal/loop 条目永远派不出去 | quiet 模式根本不 followup，只 inject | 删除 `HOLD`，改为 `WhenUnclaimed.SKIP`：没人认领时**投递当场**返回 `DROPPED(unclaimed)`，不入队（3.2） |
| R5 | 巡检把超时的 DISPATCHING 条目退回队首，但宿主执行器里那条输入还在 | 宿主稍后照样调 `handle` → 同一条目跑两次（或拿着已退回的结果跑） | 领取与执行在同一驱动里，没有这个窗口 | 输入携带**派发票据**（条目 id + 派发代次）；`handle` 时票据不是当前派发中的那张就当场 `IGNORED`（3.3 (3)）；引擎被池回收后宿主换新引擎重试也被同一规则拦下 |
| R6 | 结果在派发时就被取走，受理后、模型看到之前这一轮失败或被停 | 任务结果丢失（既不在「未取回」里，也没进上下文） | `step/start` 才结算，之前失败 `returnClaims` | 首次推理开始才算结算；之前结束一律 `onReturned`（3.3 (4)） |
| R7 | 触发点依赖「用户积压续发结束」时由宿主调 `engine.pumpProgram` | 又回到宿主调引擎特殊方法；且队列插件领取后收口晚于 `handle` 返回时，最后一次 pump 会误判「还有积压」而再无触发 | 无兜底（同 R3 的间隙） | ① `handle` 每次以非 TASK 结局返回前都 pump；② 引擎内低频巡检（缺省 2 秒）只扫「收件箱非空」的会话，兜住所有漏掉的触发；删掉宿主侧调用（3.3 (2)） |
| R8 | `pump` 在会话锁里查归属 `owned(s)` | 租约实现可能有网络 IO（InputPipeline.java:107 注释），锁内 IO 会拖住整个会话 | 单进程，无此问题 | `pump` 不查归属：goal/loop 调度器投递前已查（GoalScheduler.java:311），任务结果只存在于持有节点；非持有节点的派发由 `handle` 拒绝 `NOT_OWNER` → `DROPPED`（I5 改由 `handle` 保证） |
| R9 | 无头执行的程序输入不带主体，SERVER 模式（`scopeRequired`）下可能被作用域预检拒掉（v3 第 7 节 #1） | goal/loop 每轮都被 `SCOPE_UNAVAILABLE` 丢弃 | 单进程，无此问题 | 派发前由核心按会话补上主体：`principal(engine.getSessionPrincipal(session))`（HarnessEngine.java:704），宿主无须处理（3.3 (1)） |
| R10 | 无头线程池固定 2 线程、有界队列，goal 一轮可能几分钟 | goal 并发 4 时排队超过派发超时 → 被退回又重派（且触发 R5） | 无全局上限 | 无头执行改为守护缓存线程池，**并发由生产方约束**（goal `roundConcurrency`、loop 调度并发；任务通知没人认领时 SKIP，不走无头）；另设安全上限 64，超限按派发失败退回（3.8） |
| R11 | `WhenBusy.DROP` 只在受理被拒时生效 | goal 投递时若会话正好不可派（有用户积压），条目会留在队列里，goal 调度线程无限期 `.get()` | goal 预约仍未开始而 Agent 已空闲 → 撤回并暂停 | DROP 定义为「**此刻能派就派，否则当场丢弃**」，从不入队等待（3.2、3.3） |
| R12 | v3 在 `release()` 里判「放弃」 | `afterRun` 每次都先调 `release()`（AdmittedRequest.java:127），会把正常结束误判成放弃 | — | 放弃走单独的 `discard()`：`InputOutcome` 的 discarder 改成 `admitted::discard`（3.3 (4)） |
| R13 | goal 在会话还有后台任务在跑时照样开下一轮 | goal 轮与任务通知轮交替抢会话，goal 可能基于未完成的子任务做判断 | 预约前等子代理树工作完成（goal-round-driver index.ts:177-181） | goal/loop 的跳过条件加上「本会话有跨轮后台任务在跑」（3.6） |
| R14 | 每会话队列无上限 | 异常生产方（如插件 bug 循环投递）占满内存 | 收件箱无上限，只限单条大小 | 每会话最多 32 条排队，超出 `DROPPED(overflow)` + WARN；合并键使正常情况下每会话只有个位数条目 |
| R15 | 引擎关闭 / 会话删除期间的投递 | 关闭过程中产生的任务结果还会被投递、派发 | teardown 产生的结果不通知、不唤醒（tool-jobs index.ts:373；manager.ts:1335） | `closed` 或会话已删除时 `offer` 直接返回 CANCELLED；TaskTalent 对拆除导致的结束不投递（3.5） |
| R16 | 渲染只在派发前做一次 | 渲染之后、开轮之前（宿主执行器排队期间）goal 被暂停或替换、loop 任务被禁用，仍会开出一轮过期的程序轮 | pre-step 校验，且下游 hook 之后再校验一次（goal-round-driver index.ts:400-450） | `Rendered.stillValid(...)`：受理成功后、装配前再判一次，失效则释放占位、`onReturned`、`DROPPED(stale)`（3.2、3.3 (3)） |

另外两点核对后确认不是问题：

- **受理窗口**：用户输入在程序条目派发中到达，会先被受理（R1），程序那条随后在 `handle` 里被拒 `BUSY` → 按 `WhenBusy` 处理，`onReturned` 把已取走的结果退回，由用户这一轮在推理前送达。最终一致，不丢不重。
- **宿主读到的文本**：`HarnessHost.submit` 在 `handle` 之后用 `in.getText()` 组装 `HostInput`（HarnessHost.java:615），程序输入在派发前已渲染好，宿主看到的就是最终文本。`HarnessInput.text` 是 final（HarnessInput.java:77），所以不能像 deepseek 那样在受理后再渲染，只能派发前渲染 + 票据 + 退回。

---

## 2. 要改的现有代码位置

| 位置 | 现状 | 要改什么 |
|---|---|---|
| SessionControl.java:186-193 | `isIdle` = 没被占用、且没有用户积压 | 再加上「程序收件箱有排队 / 派发中 / 运行中的条目」。只影响 `engine.isIdle`（goal/loop 跳过判定），**不影响受理** |
| SessionControl.java:259 | 受理判定 `busyNow` = 忙 / 受理中 / 有用户积压 | **不动**：程序收件箱不参与，用户输入永远先受理（R1） |
| SessionControl.java:240、255-257 | 派发线程（`onDispatchThread`）上的输入免于待审批拦截 | 不动。程序收件箱**不走** `RunDispatch`，因此不享受这个豁免 |
| SessionControl.java:285 | 程序输入遇到会话忙直接 `REJECTED BUSY` | 不动；由收件箱根据 `WhenBusy` 决定退回队首还是丢弃 |
| InputPipeline.java:107-125 | 归属 → 主体/作用域预检 | 之后新增 0d：输入带派发票据时校验（R5），不是当前派发中的那张就当场 `IGNORED` |
| InputPipeline.java:128-161 | 受理之后：占位交给请求、登记 afterRun 回调 | 新增：处理「没受理」和「装配完成」两种结局；用户输入被受理时清零连续唤醒计数；discarder 改为 `admitted::discard`（R12） |
| InputPipeline.handle 全部返回点 | — | 非 TASK 结局返回前 pump 一次（R7），含 HITL 只写决策的分支（InputPipeline.java:219） |
| AdmittedRequest.java:125-161 | `afterRun`：释放占位、收尾后台任务、执行宿主回调 | 新增：结算条目（首次推理前结束则退回，R6）；最后再 pump 一次；新增 `discard()` |
| HarnessEngine.java:2285 | 构造 `AdmittedRequest` | 把收件箱的引用传进去 |
| HarnessEngine.java:365-372 | `isQuiescent` | 收件箱有排队 / 派发中 / 运行中的条目时算不静默 |
| HarnessEngine 内部拦截器 | — | 新增 `ProgramRoundInterceptor.onReasonStart`：标记本会话运行中条目「已开始推理」（结算点，对应 deepseek `step/start`） |
| TaskTalent.java:616、979、996-1035、1103-1144 | 唤醒回调注册 + `wakeIfIdle` | 删掉，改成无条件投递（3.5，R3） |
| TaskTalent | 只有引擎级 `hasRunningSubtasks()`（TaskTalent.java:439） | 新增会话级的 `hasRunningSubtasks(AgentSession)`（`@Internal`），供 goal/loop 跳过判定（R13，放在哪实现时确认） |
| HarnessHost.java:792、799、1038-1100、1215-1249 | 续发；开轮时通道传 null；注册三套回调；`wakeForTasks`；`runProgram` | 注册一个派发器；开轮时按输入带上通道；删 `wakeForTasks`、`runProgram`、`ProgramResult` |
| HostRun.java:80 | `isProgram()` = 开轮时传了通道 | 语义不变；开轮时补上通道后，后台轮次识别就正确了 |
| GoalRuntime.java:366-415、472-485；LoopScheduler.java:667-720 | 调执行器；按 `isIdle` 跳过 | 没有显式注册执行器时改走收件箱；跳过条件加「有后台任务在跑」 |
| soloncode WebHostSink.java:94-99（另有 CliHostSink.java:124、DesktopRunSink.java:205） | 按来源通道 + `ATTR_TASK_REPORT` 特判 | 删掉，改用 `run.isProgram()` 和 `TaskNoticeEvent` |

---

## 3. 设计

### 3.1 条目的生命周期

```
   offer(round)
     │ 引擎已关闭 / 会话已删除 ─────────────────────────────► CANCELLED
     │ 没人认领且 SKIP ─────────────────────────────────────► DROPPED(unclaimed)
     │ DROP 且此刻不可派 ───────────────────────────────────► DROPPED(busy)
     │ 合并键命中「排队中」条目 → 返回已有条目的 future
     │ 排队数超上限 ────────────────────────────────────────► DROPPED(overflow)
     ▼
   QUEUED
     │ pump(): 会话未被占用（含待审批）、没有用户积压、没有派发中/运行中的条目
     ▼
   DISPATCHING（发出票据 itemId#gen）
     │ render 返回 null ───────────────────────────────────► DROPPED(stale)
     │ 派发器抛异常 / 超时未调 handle ── 作废票据、onReturned ─► 退回队首 QUEUED
     │ 宿主 handle(input)
     │   票据不是当前这张 ──────────────────────────────────► 该次 handle 返回 IGNORED（条目状态不变）
     │   受理被拒 BUSY / HITL_PENDING ── onReturned ──► REQUEUE: 退回队首；DROP: DROPPED(busy)
     │   受理被拒其它 / IGNORED / REPLY ── onReturned ──────► DROPPED(...)
     │   受理后二次校验失败（stillValid）── onReturned ─────► DROPPED(stale)
     │   TASK ── onAdmitted ──────────────────────────────► RUNNING
     ▼
   RUNNING
     │ 首次 onReasonStart → started = true（结算点）
     │ afterRun（运行句柄已注销）
     │   started == false（开流前失败、被停）── onReturned ──► FAILED / CANCELLED(not_started)
     │   started == true ──► COMPLETED / MAX_TURNS / SUSPENDED / CANCELLED / FAILED
     │ 宿主拿到 TASK 后 discard ── onReturned ───────────────► CANCELLED(discarded)
     ▼
   停止 / 清空 / 删除 / 关闭：排队中的 → CANCELLED；运行中的由 afterRun 收口
```

**不变式**（第 4、5 节的测试据此断言）：

- I1：每个 future 都会恰好完成一次。
- I2：同一会话任何时刻最多只有一个条目处于 DISPATCHING 或 RUNNING。
- I3：用户输入优先：程序条目不阻塞用户受理；有用户积压时不派发程序条目；程序收件箱内部先进先出。
- I4：会话被占用时（含待审批）不派发。
- I5：程序轮只在持有会话归属的节点上运行（由 `handle` 的 `NOT_OWNER` 保证）。
- I6：已领取的内容要么被模型看到（首次推理开始），要么经 `onReturned` 退回，不会凭空消失。
- I7：同一条目同一时刻至多一张有效票据；作废票据的 `handle` 不会开轮。

### 3.2 公开 API（拟议）

新包 `org.noear.solon.ai.harness.inbox`，要登记进 `HarnessPackageBoundaryTest`。

```java
/** 一次程序轮次的投递请求（插件用；宿主不直接使用） */
@Preview("4.2")
public final class ProgramRound {
    /** REQUEUE：派发失败或被抢先时退回队首等下次；DROP：此刻能派就派，否则当场丢弃（从不排队等待） */
    public enum WhenBusy { REQUEUE, DROP }
    /** 没有宿主派发器认领该会话时：RUN_HEADLESS 由引擎在后台执行；SKIP 当场丢弃（相当于 quiet，内容留给下一轮推理前送达） */
    public enum WhenUnclaimed { RUN_HEADLESS, SKIP }

    @FunctionalInterface
    public interface Renderer {
        /** 派发那一刻才调用（会话锁外）。返回 null = 已过期或已无内容，丢弃 */
        @Nullable Rendered render();
    }

    private final String channel;
    private final Renderer renderer;
    private String coalesceKey;                                   // null = 不合并；只与「排队中」的条目合并（R2）
    private WhenBusy whenBusy = WhenBusy.REQUEUE;
    private WhenUnclaimed whenUnclaimed = WhenUnclaimed.RUN_HEADLESS;

    public static ProgramRound of(String channel, Renderer renderer) { ... }
    public ProgramRound coalesce(String key) { ... }
    public ProgramRound whenBusy(WhenBusy v) { ... }
    public ProgramRound whenUnclaimed(WhenUnclaimed v) { ... }
}

/** 渲染结果：输入 + 领取被确认 / 被退回时的回调（「先取走、没被模型看到就还回去」） */
@Preview("4.2")
public final class Rendered {
    public static Rendered of(HarnessInput input) { ... }      // input 必须由 HarnessInput.ofProgram(...) 创建
    public Rendered onAdmitted(Runnable r) { ... }             // 结局为 TASK 时，在开流之前执行
    public Rendered onReturned(Runnable r) { ... }             // 退回队首、丢弃、或首次推理前结束时执行（至多一次）
    public Rendered stillValid(Supplier<Boolean> check) { ... } // 可选：受理后、装配前再判一次，返回 false = 已过期（R16）
}

/** 一轮的结局 */
@Preview("4.2")
public final class RoundResult {
    public enum Reason { COMPLETED, MAX_TURNS, SUSPENDED, CANCELLED, FAILED, DROPPED }
    public Reason getReason();
    public boolean isStarted();                 // 是否进入过推理（false 时领取的内容已经 onReturned）
    @Nullable public String getFinalText();
    public long getTotalTokens();
    public List<String> getSucceededTools();   // 本轮成功的工具名（goal 用来判断有没有实际动作的证据）
    @Nullable public Throwable getError();
    @Nullable public String getDropCause();     // unclaimed / busy / overflow / stale / hitl_pending / rejected:<code> / ignored / reply / not_started / discarded
}

/** 宿主派发器：任意线程调用，不得阻塞 */
@FunctionalInterface
public interface ProgramDispatcher {
    /** 宿主把 input 交给自己的执行器，然后调 engine.handle(input) 或 host.submit(...)。抛异常 = 没派出去，条目退回队首 */
    void dispatch(HarnessInput input);
}
```

引擎上只新增两个方法：

```java
/** 插件投递用（goal / loop / TaskTalent）。引擎已关闭或会话已删除时，返回一个已完成为 CANCELLED 的 future */
@Preview("4.2")
public CompletableFuture<RoundResult> submitProgram(AgentSession session, ProgramRound round);

/** 宿主可选：把后台轮次推到自己的 UI。用 HarnessHost 时由它自动注册；不注册 = goal/loop 由引擎在后台自己跑、任务通知留到下一轮 */
@Preview("4.2")
public void addProgramDispatcher(String channel, @Nullable Predicate<String> claim, ProgramDispatcher dispatcher);
```

**对外接口数量前后对比：**

| | 现在                                                                                                              | 改后 |
|---|-------------------------------------------------------------------------------------------------------------------|---|
| 宿主要注册的回调 | `TaskTalent.addWakeHandler`、`GoalExtension.addExecutor`、`LoopExtension.addExecutor`（3 套，返回值约定各不相同） | `addProgramDispatcher`（1 个，无返回值）；用 HarnessHost 时为 0 |
| 宿主要识别的特殊输入 | 来源通道 + `ATTR_TASK_REPORT`                                                                                     | `run.isProgram()` + `TaskNoticeEvent` |
| 宿主要调的引擎方法 | 唤醒回调里 `host.submit` → `engine.handle`，外加切线程、等 30 秒、返回 true/false                                 | 只有 `engine.handle(input)` |

### 3.3 引擎内部

**(1) `ProgramInbox`（包内可见；每个会话一份，放在会话属性里；另有引擎级「非空会话」登记表供巡检）**

```java
final class ProgramInbox {
    static final String ATTR = "harness:program_inbox";

    static final class Item {
        final String id = "pi_" + UUID.randomUUID();
        final ProgramRound round;
        final CompletableFuture<RoundResult> result = new CompletableFuture<>();
        volatile Rendered rendered;     // 渲染后才有
        volatile long dispatchedAt;
        volatile int gen;               // 派发代次：每次派发 +1，票据 = id#gen（R5）
        volatile boolean started;       // 首次推理已开始（结算点，R6）
        final AtomicBoolean returned = new AtomicBoolean();   // 本次派发的 onReturned 至多一次（重新派发时复位）
        Item(ProgramRound round) { this.round = round; }
    }

    static final class Box {
        final Deque<Item> queue = new ArrayDeque<>();
        Item dispatching;                                           // DISPATCHING，最多一个（I2）
        Item running;                                               // RUNNING，最多一个
        final Map<String, Integer> consecutive = new HashMap<>();   // 按通道计连续唤醒；用户输入被受理时清零
    }

    private final HarnessEngine engine;
    private final List<DispatcherClaim> dispatchers = new CopyOnWriteArrayList<>();
    private final Set<AgentSession> nonEmpty = ConcurrentHashMap.newKeySet();   // 巡检只扫这些会话（R7）
    private final ExecutorService headless;   // 守护缓存线程池，安全上限 programHeadlessMaxThreads（R10）
    private volatile boolean closed;

    CompletableFuture<RoundResult> offer(AgentSession s, ProgramRound r) {
        if (closed || engine.isRemoved(s)) return completed(RoundResult.cancelled("closed"));      // R15（isRemoved 实现时确认）
        if (dispatcherOf(s.getSessionId(), r) == null) return completed(RoundResult.dropped("unclaimed"));   // SKIP（R4）
        Item item;
        synchronized (s.attrs()) {
            Box box = box(s, true);
            if (r.whenBusy() == ProgramRound.WhenBusy.DROP && dispatchableNow(s, box) == false) {
                return completed(RoundResult.dropped("busy"));                                    // R11
            }
            item = findQueuedByKey(box, r.coalesceKey());       // 只在 queue 里找（R2）
            if (item == null) {
                if (box.queue.size() >= maxQueued) return completed(RoundResult.dropped("overflow"));   // R14
                item = new Item(r);
                box.queue.addLast(item);
                nonEmpty.add(s);
            }
        }
        pump(s);
        return item.result;
    }

    /** 会话锁内调用：此刻是否可以派发（I2、I3、I4） */
    private boolean dispatchableNow(AgentSession s, Box box) {
        return box.dispatching == null && box.running == null && box.queue.isEmpty()
                && engine.status(s).isOccupied() == false && hasUserBacklog(s) == false;
    }

    /** 唯一的派发入口。所有触发点都调它；可重入，调多少次都没有副作用。不查归属（R8）。 */
    void pump(AgentSession s) {
        while (true) {
            final Item head;
            synchronized (s.attrs()) {
                Box box = box(s, false);
                if (closed || box == null) return;
                skipDone(box);                                                     // 调用方已取消的
                if (box.queue.isEmpty()) {
                    if (box.dispatching == null && box.running == null) nonEmpty.remove(s);
                    return;
                }
                if (box.dispatching != null || box.running != null) return;       // I2
                if (engine.status(s).isOccupied() || hasUserBacklog(s)) return;    // I3、I4（isOccupied 含待审批）
                head = box.queue.pollFirst();
                head.gen++;
                head.returned.set(false);
                box.dispatching = head;                                            // 先占住位置
            }
            Rendered r = safeRender(head);                                         // 锁外渲染
            if (r == null) {
                clearDispatching(s, head);
                head.result.complete(RoundResult.dropped("stale"));
                continue;
            }
            head.rendered = r;
            head.dispatchedAt = System.currentTimeMillis();
            HarnessInput in = r.input();
            if (in.getPrincipal() == null) in.principal(engine.getSessionPrincipal(s));   // R9
            in.programTicket(head.id + "#" + head.gen);                             // @Internal（R5）
            ProgramDispatcher d = dispatcherOf(s.getSessionId(), head.round);
            try {
                if (d == null) throw new IllegalStateException("dispatcher gone");  // 投递后派发器被移除
                d.dispatch(in);
            } catch (Throwable e) {
                LOG.warn("[Harness][program] dispatch failed: session={}, channel={}", s.getSessionId(), head.round.channel(), e);
                returnItem(head);                                                  // onReturned（至多一次）
                returnToFront(s, head);                                            // 作废票据、清 dispatching
            }
            return;                                                                // 一次只派一条
        }
    }

    // ----- 由 InputPipeline / AdmittedRequest / 拦截器回调 -----

    /** 票据校验（InputPipeline 0d）：只有当前派发中的那张票据有效（I7）；无效返回 null → handle 返回 IGNORED */
    @Nullable Item acceptTicket(AgentSession s, String ticket) { ... }

    /** 受理判定没通过（REJECTED 等） */
    void onNotAdmitted(AgentSession s, Item item, InputOutcome outcome) {
        if (takeDispatching(s, item) == false) return;
        returnItem(item);
        boolean retryable = outcome.getKind() == InputOutcome.Kind.REJECTED
                && (outcome.getRejectReason() == RejectReason.BUSY || outcome.getRejectReason() == RejectReason.HITL_PENDING);
        if (retryable && item.round.whenBusy() == ProgramRound.WhenBusy.REQUEUE) {
            returnToFront(s, item);                                             // 等 afterRun / handle 出口 / 巡检的 pump
        } else {
            item.result.complete(RoundResult.dropped(dropCauseOf(outcome)));
        }
    }

    /** 装配完成：TASK 记为 RUNNING，其余结局丢弃 */
    void onAssembled(AgentSession s, Item item, InputOutcome outcome, @Nullable AdmittedRequest request) {
        if (takeDispatching(s, item) == false) return;
        if (outcome.getKind() == InputOutcome.Kind.TASK && request != null) {
            synchronized (s.attrs()) {
                Box box = box(s, false);
                box.running = item;
                box.consecutive.merge(item.round.channel(), 1, Integer::sum);
            }
            runQuietly(item.rendered.onAdmitted());
            request.bindProgramItem(item);                                      // afterRun / discard 时收口
        } else {
            returnItem(item);
            item.result.complete(RoundResult.dropped(dropCauseOf(outcome)));
        }
    }

    /** ProgramRoundInterceptor.onReasonStart：本会话运行中条目进入推理（结算点，对应 deepseek step/start） */
    void onReasonStart(AgentSession s) {
        Item it = running(s);
        if (it != null) it.started = true;
    }

    /** 本轮结束（afterRun 里、运行句柄注销之后）或被放弃（discard） */
    void onRunEnded(AgentSession s, Item item, RoundResult r) {
        if (item.started == false) returnItem(item);                             // I6（R6）
        synchronized (s.attrs()) {
            Box box = box(s, false);
            if (box != null && box.running == item) box.running = null;
        }
        item.result.complete(r);   // 幂等
    }

    void onUserAdmitted(AgentSession s) { ... }   // 用户输入被受理（TASK，非程序输入）：清零连续唤醒计数（D5）
    int consecutive(AgentSession s, String channel) { ... }
    void cancelQueued(AgentSession s, String cause) { ... }   // 停止 / 清空 / 删除：排队中 → CANCELLED；运行中的由 afterRun 收口
    void close() { ... }                                      // 引擎关闭：全部 CANCELLED，此后 offer 直接返回已完成的 future

    /** 巡检（R7）：每 programSweepIntervalMs 扫一次 nonEmpty：派发超时的作废票据、退回队首（R5），然后 pump */
    void sweep() { ... }
}
```

锁外渲染期间，会话可能被一条用户输入抢先占用。这没关系：派发出去的输入会在受理时被拒（`BUSY`），按 3.7 处理；`onReturned` 会把已经取走的结果退回去（I6）。

**(2) 触发点：什么时候调 `pump`**

| 触发点 | 位置 | 说明 |
|---|---|---|
| `offer` | ProgramInbox | 会话正好空闲时立刻派发 |
| 一轮运行结束 | `AdmittedRequest.afterRun` 末尾，在宿主回调之后 | 宿主回调里先续发用户积压（I3），若开出了新一轮，pump 看到会话被占用而返回 |
| `handle` 以非 TASK 结局返回 | InputPipeline 所有返回点（含 HITL 只写决策、命令 REPLY、IGNORED、REJECTED、DEFERRED） | 待审批写完、积压里的命令被消化等「没开轮但状态变了」的情况（R7） |
| 巡检 | 引擎内单个守护定时线程，缺省 2 秒，只扫非空会话 | 兜住所有漏掉的触发（如队列插件收口晚于 `handle` 返回、宿主派发器丢单）；空闲引擎上开销为零 |

宿主侧不再需要任何调用（v3 的 `engine.pumpProgram` 删除）。SERVER 模式「拿到会话归属」也不必单独挂钩：归属转移后 goal/loop 下一个节拍会在新节点投递，任务结果只在原节点内存里。

**不会丢唤醒的论证（对应 D2，并说明与 deepseek 间隙的区别）**：`offer` 是「先在锁里入队，再 pump」；`afterRun` 是「先注销运行句柄，再 pump」。两边都在同一把会话锁里先看占用、再看队列：

- 若 `offer` 的 pump 先执行：运行句柄还在，看到会话被占用就返回；之后 `afterRun` 的 pump 一定能看到这个条目。
- 若 `afterRun` 的 pump 先执行：条目还没入队，直接返回；之后 `offer` 的 pump 看到会话空闲，自己派发。

deepseek 的间隙出在「判定还有没有活」与「把状态改回空闲」不在同一临界区（agent.ts:273 之后的微任务）。我们的「运行句柄注销」先于 pump，且 pump 的占用判断与取条目在同一把锁里，所以没有这个间隙；巡检再兜一层。S1 压测专门验证。

**(3) `InputPipeline.handle` 的改动（拟议补丁）**

```java
// 0d. 程序派发票据（R5）：放在 0a 归属之前（InputPipeline.java:107 之前），只有当前派发中的那张有效
ProgramInbox.Item item = null;
final String ticket = input.getProgramTicket();                  // @Internal，没有则为 null
if (ticket != null) {
    item = programInbox.acceptTicket(session, ticket);
    if (item == null) {
        LOG.debug("[Harness][program] stale ticket ignored: session={}, ticket={}", session.getSessionId(), ticket);
        return pumpAndReturn(session, InputOutcome.ignored());
    }
}

// 0a 归属 / 0b 主体与作用域预检 / 0c 受理判定：任一拒绝都先交给收件箱收口（矩阵第 9-12 行）
AdmissionDecision admission = precheckAndAdmit(input);            // 原 0a/0b/0c 原样合并
InputOutcome early = admission.getOutcome();                      // 拒绝结局；放行为 null
if (early != null) {
    if (item != null) programInbox.onNotAdmitted(session, item, early);
    return pumpAndReturn(session, early);
}

// 0e. 二次校验（R16，对应 deepseek pre-step）：已占位、未装配
final AdmissionGate.Hold hold = admission.getHold();
if (item != null && item.rendered.isStillValid() == false) {
    hold.close();
    programInbox.onNotAdmitted(session, item, InputOutcome.ignored());   // onReturned + DROPPED(stale)
    return pumpAndReturn(session, InputOutcome.ignored());
}
// ... 原有 assemble(input) 与占位绑定；占位绑定处 discarder = admitted::discard（R12）...
if (item != null) {
    programInbox.onAssembled(session, item, outcome, admitted);
} else if (outcome.getKind() == InputOutcome.Kind.TASK && input.isProgram() == false && outcome.isBesideRunning() == false) {
    programInbox.onUserAdmitted(session);
}
return outcome.getKind() == InputOutcome.Kind.TASK ? wrapped : pumpAndReturn(session, wrapped);   // R7
```

- `pumpAndReturn` 只是「先 `programInbox.pump(session)` 再返回」。HITL 分支（InputPipeline.java:219）在 `assemble` 里返回 `InputOutcome.hitl`，同样经这个出口 pump。
- 票据检查放在最前面：归属、主体、作用域任一拒绝都能当场收口（`DROPPED(rejected:<code>)`），不会把条目挖在派发中等超时、再无限重派。
- 二次校验放在受理之后：此时已经占位，校验通过到开流之间不会再有别的输入插进来；goal 的暂停 / 替换与校验之间仍有极小窗口，由 goal 自己的 `commit` 锁在 `GoalOutcomes` 侧按「已暂停」当 skip 兜住。

**(4) `AdmittedRequest` 的改动（拟议）**

```java
private volatile ProgramInbox.Item programItem;
private volatile Throwable lastError;      // 覆写 call()/stream() 记录错误（能否覆写，实现时确认）

void bindProgramItem(ProgramInbox.Item item) { this.programItem = item; }

@Override
protected void afterRun() {
    release();
    endBackgroundTasks();                   // 可能投递新的任务通知：只与排队中的合并，不会并进本条（R2）
    settleProgramItem();                    // 新增：在宿主回调之前完成 future（goal 线程可以更早拿到结果）
    try {
        for (Runnable hook : afterRunHooks) { ... }   // 原样
    } finally {
        if (decrementIfPositive(countedStreams)) activeRuns.decrementAndGet();
        if (session != null) programInbox.pump(session);   // 新增：收敛点
    }
}

/** InputOutcome#discard() 的新目标（R12）：释放占位 + 程序条目以 CANCELLED(discarded) 收口 */
void discard() {
    release();
    ProgramInbox.Item item = programItem;
    if (item != null) programInbox.onRunEnded(session, item, RoundResult.cancelled("discarded"));
}

private void settleProgramItem() {
    ProgramInbox.Item item = programItem;
    if (item == null || session == null) return;
    ReActTrace trace = traceOf(session);    // 父类要开放 trace 的读取，实现时确认
    programInbox.onRunEnded(session, item, RoundResults.of(trace, session, lastError, item.started));
}
```

`RoundResults.of` 的映射规则：

```java
static RoundResult of(@Nullable ReActTrace t, AgentSession s, @Nullable Throwable err, boolean started) {
    if (started == false)                        return err != null ? RoundResult.failed(err).notStarted()
                                                                    : RoundResult.cancelled("not_started");
    if (HitlCard.pendingCount(s) > 0)            return RoundResult.suspended();
    if (t == null)                               return RoundResult.failed(err != null ? err : new IllegalStateException("no trace"));
    if (t.isCancelled())                         return RoundResult.cancelled("stopped");
    if (err != null)                             return RoundResult.failed(err);
    if (t.isMaxTurnsReached() && t.isAbnormal()) return RoundResult.maxTurns(t.getFinalAnswer(), tokens(t), tools(t));
    return RoundResult.completed(t.getFinalAnswer(), tokens(t), tools(t));
}
// tokens(t) = t.getMetrics().getTotalTokens()
// tools(t)：从本轮的工具结果消息里取成功的工具名，算法与 GoalOutcome.done(ReActResponse) 一致（GoalOutcome.java:93-110）
```

`ProgramRoundInterceptor`（引擎内部拦截器，和 TaskTalent 拦截器同级装配）只做一件事：`onReasonStart` 时调 `programInbox.onReasonStart(session)`。它必须排在 TaskTalent 拦截器**之前**，保证 `TaskNoticeEvent` 推出时条目已标记开始。

### 3.4 宿主 `HarnessHost`（拟议补丁）

```java
private void bindProgramRuns(String tenant, HarnessEngine engine) {
    if (programRuns == false) {
        return;   // 不注册：goal/loop 由引擎在后台自己跑，任务通知按 SKIP 留到下一轮（与现在 programRuns(false) 一致）
    }
    // 只注册一个派发器，替代原来 goal、loop、task 的三套注册
    engine.addProgramDispatcher(EXECUTOR_CHANNEL, programFilter, in ->
            executor.execute(wrap.apply(tenant, () -> submit(tenant, in.getSession().getSessionId(), in))));
}
```

`startRun` 补上通道（改 HarnessHost.java:799）：

```java
final ActiveRun ar = openRun(c, outcome, input, programChannelOf(in), observer, adm);

private static String programChannelOf(@Nullable HarnessInput in) {
    return in != null && in.isProgram() ? in.getOrigin().getChannel() : null;   // goal / loop / task_notification
}
```

- `submit` 遇到 `ENGINE_CLOSED` 会换新引擎重试一次（HarnessHost.java:610-613）。程序输入带的票据在新引擎里查不到，`handle` 返回 `IGNORED`（R5），不会在新引擎上开出一轮没有条目跟踪的程序轮；旧引擎关闭时条目已 CANCELLED。
- 宿主执行器拒绝任务（`RejectedExecutionException`）从 `dispatch` 抛出，按派发失败退回队首。

要删掉的：

- `wakeForTasks`、`WAKE_SUBMIT_TIMEOUT_MS`、`ATTR_TASK_REPORT`
- `runProgram`、`ProgramResult`
- `evidenceCalls` 的统计（HarnessHost.java:1290、1329）：证据改由 `RoundResult.getSucceededTools()` 提供

**宿主 sink 改完的样子（soloncode WebHostSink）：**

```java
@Override
public void admitted(HostInput input) {
    ...
    if (input.isDispatched()) {
        // 队列续发：原样
    } else if (input.getDisposition() == Disposition.STARTED && input.getHarnessInput() != null
            && input.getHarnessInput().isProgram()) {
        // 后台轮次（goal / loop / task_notification）统一补一条用户输入；任务报告改由本轮的 TaskNoticeEvent 带出
        gate.emitToClient(ctx, input.getSessionId(),
                WebEvent.ofUserInput(input.getText(), input.getOrigin().getChannel()));
    } else if (WebInputAttrs.isEcho(input)) { ... }
}
// event() 里：TaskNoticeEvent → TaskNoticePayload（WebEventMapper.java:140 已有，不变）
```

`HostInput` 能否取到原始 `HarnessInput`，实现时确认；没有就补一个只读访问方法。展示上可参考 deepseek：插件发起的轮次按来源渲染成「触发卡片」（标题、图标按通道映射），而不是普通用户气泡（`client/ui-chat/src/client/chat/turn-trigger.ts:35-88`）。

### 3.5 TaskTalent（拟议补丁）

```java
// 新配置（经 HarnessEngine.Builder 透传）
public enum CompletionDelivery { QUIET, WAKEUP }
private volatile CompletionDelivery completionDelivery = CompletionDelivery.WAKEUP;
private volatile int maxConsecutiveWakes = 0;            // 0 = 不限（与 deepseek 缺省一致）

/**
 * 原 wakeIfIdle。调用点：任务结束（worker 线程）与 endRound（afterRun 里）。
 * 不看会话忙不忙（R3）：忙时投进去的条目，若结果在本轮推理前被取走，派发时渲染为空自动丢弃。
 */
private void deliver(AgentSession session, boolean byTeardown) {
    if (byTeardown) return;                                                        // 拆除 / 关闭产生的结果不投（R15、D5）
    SubTaskQueue<AsyncTask> queue = SubTaskQueue.of(session, false);
    if (queue == null || queue.hasUncollectedDone() == false) return;
    if (completionDelivery == CompletionDelivery.QUIET) return;                    // 留到下一轮推理前送达
    if (maxConsecutiveWakes > 0
            && inbox.consecutive(session, SOURCE_TASK_NOTICE) >= maxConsecutiveWakes) {
        LOG.debug("task notice wake budget spent: session={}", session.getSessionId());
        return;                                                                    // 用尽：降级为下一轮推理前送达（D5）
    }
    engine.submitProgram(session, ProgramRound.of(SOURCE_TASK_NOTICE, () -> renderNotice(session))
            .coalesce(SOURCE_TASK_NOTICE)                                          // 只与排队中的合并（R2）
            .whenBusy(ProgramRound.WhenBusy.REQUEUE)
            .whenUnclaimed(ProgramRound.WhenUnclaimed.SKIP));                      // 没人认领：不入队（R4）
}

/** 派发那一刻才收集：已被 task_wait / task_stop / 推理前送达取走的不会出现；一条都没有 → null（丢弃） */
@Nullable
private Rendered renderNotice(AgentSession session) {
    SubTaskQueue<AsyncTask> queue = SubTaskQueue.of(session, false);
    if (queue == null) return null;
    final List<AsyncTask> done;
    final List<AsyncTask> rest;
    synchronized (queue) {
        for (AsyncTask t : queue.uncollected()) {                                  // 跟随用户停止而停下的：不报（原有口径，TaskTalent.java:1115-1119）
            if (t.ctx.aborted && t.result.isDone()) queue.collect(t);
        }
        done = queue.collectDone(this::sizeOf, RESULT_BATCH_CHARS);
        if (done.isEmpty()) return null;
        rest = queue.uncollected();
    }
    final Locale locale = done.get(0).ctx.locale;
    final List<Map<String, Object>> report = noticeReport(queue, done, rest);
    HarnessInput in = HarnessInput.ofProgram(session, noticeText(queue, done, rest, locale), SOURCE_TASK_NOTICE).locale(locale);
    return Rendered.of(in)
            .onAdmitted(() -> queue.pendingNoticeReport = report)                  // 本轮首次推理前推 TaskNoticeEvent
            .onReturned(() -> {                                                    // 没被模型看到：退回「未取回」（I6）
                synchronized (queue) { queue.uncollect(done); queue.pendingNoticeReport = null; }
            });
}

// 拦截器 onReasonStart：原有的 deliverFinished 之前加一段（ProgramRoundInterceptor 已先标记 started）
List<Map<String, Object>> pending = queue.takePendingNoticeReport();
if (pending != null) trace.pushAgentEvent(new TaskNoticeEvent(trace, pending));
```

- **去重（对应 D5 的撤回）**：结果在派发时才收集，已被 `task_wait` 取走的不会再出现在通知里；全被取走时 `render` 返回 null，条目直接丢弃。模型自己 `task_stop` 的任务，结果已随 `task_stop` 返回并被收取，同理不会再通知（对应 deepseek `job_kill` 不通知）。
- **通知轮期间又完成的任务**（R2）：本轮还有推理时，由推理前送达带进本轮；本轮最后一次推理之后才完成的，任务结束或 `endRound` 时投出一条新的排队条目，本轮结束后派发（对应 deepseek 轮末 `hasPending` 再开一轮）。
- **自激保护**：每个被唤醒的轮次又启动任务时，靠 `maxConsecutiveWakes` 截断；只有用户输入被受理才清零（D5）。
- **要删除的**：`addWakeHandler`、`WakeClaim`、`wakeHandlerOf`、`wakePending`、`TaskWakeHandler`。
- **`endRound` 的分支**（TaskTalent.java:820）：判断条件从「有没有人认领唤醒」改成显式配置 `crossRound`（缺省 true）。没装派发器时走 SKIP，结果留到下一轮推理前送达，不会丢。

### 3.6 goal / loop（拟议补丁）

```java
// GoalRuntime.execute（GoalRuntime.java:366-415）
GoalOutcome execute(String sessionId, String prompt, @Nullable Locale locale) throws Exception {
    AgentSession session = engine.getSessionOrNull(sessionId);
    if (session == null) return GoalOutcome.skip("session not found");
    final Goal expected = state(session);
    final Supplier<Boolean> valid = () -> {
        Goal now = state(session);
        return now != null && now == expected && now.getStatus().isActive();
    };
    RoundResult r = engine.submitProgram(session, ProgramRound.of("goal", () ->
                valid.get()                                      // 派发前目标被暂停或替换：丢弃（D4）
                    ? Rendered.of(HarnessInput.ofProgram(session, prompt, "goal").locale(locale)).stillValid(valid)   // 受理后再判一次（R16）
                    : null)
            .coalesce("goal")
            .whenBusy(ProgramRound.WhenBusy.DROP)               // 此刻不可派就丢弃，5 秒后由调度器再排（R11）
            .whenUnclaimed(ProgramRound.WhenUnclaimed.RUN_HEADLESS))
        .get();                                                  // 只等「已派出」的一轮；调度器 stopAll 时中断
    return GoalOutcomes.of(r);
}

final class GoalOutcomes {
    static GoalOutcome of(RoundResult r) throws Exception {
        switch (r.getReason()) {
            case COMPLETED:
            case MAX_TURNS:
                if (r.getFinalText() == null || r.getFinalText().trim().isEmpty()) {
                    return GoalOutcome.skip("no final answer");              // 与 ProgramResult.java:42-44 同一口径
                }
                return GoalOutcome.done(r.getFinalText(), hasEvidence(r.getSucceededTools()), r.getTotalTokens());
            case FAILED:
                if (r.isStarted() == false) return GoalOutcome.skip("not_started");   // 没进推理的失败不计入熔断
                throw asException(r.getError());                             // 进入分级熔断（GoalRuntime.java:1120 起）
            case SUSPENDED:
            case CANCELLED:
            case DROPPED:
            default:
                return GoalOutcome.skip(r.getReason().name().toLowerCase() + (r.getDropCause() == null ? "" : ":" + r.getDropCause()));
        }
    }
    private static boolean hasEvidence(List<String> tools) {
        for (String t : tools) if (GoalOutcome.isEvidenceTool(t)) return true;
        return false;
    }
}
```

- **跳过条件**（GoalRuntime.java:472-485 `isBusy`）：在 `engine.isIdle(session) == false` 之外，再加「本会话有跨轮后台任务在跑」（R13，对应 deepseek 预约前等子代理树完成）。后台任务结束会触发任务通知轮，goal 等它们处理完再继续。
- `executeBudgetWrapUp`（GoalRuntime.java:1108-1116）也走 `execute`，不用另外改。

**loop**（LoopScheduler.java:667-720）改法相同：

```java
final Supplier<Boolean> valid = () -> get(sessionId, task.getId()) == task && task.isEnabled() && task.isCancelled() == false;
RoundResult r = engine.submitProgram(session, ProgramRound.of("loop", () ->
            valid.get() ? Rendered.of(HarnessInput.ofProgram(session, prompt, "loop").locale(locale)).stillValid(valid) : null)
        .coalesce("loop:" + task.getId())
        .whenBusy(ProgramRound.WhenBusy.DROP)
        .whenUnclaimed(ProgramRound.WhenUnclaimed.RUN_HEADLESS))
    .get();
return LoopOutcomes.of(r);                         // COMPLETED → done；FAILED（已开始）→ failed；其余 → skip
```

- 同一 loop 任务「最多一个在途」由调度器保证（一次执行没返回前不会再触发同一任务），对应 deepseek 的 `executing` 集合。
- 跳过条件同 goal（LoopScheduler.java:705-720）。
- loop 取不到会话时直接 skip，不调用 `engine.getSession(sessionId)` 新建会话（已确认 DEC-1）。
- loop 忙时保持跳过，使用 `WhenBusy.DROP`，不进入程序收件箱等待（已确认 DEC-5）。

**直接删除（已确认 DEC-2）**：`GoalExecutor`、`LoopExecutor`、`GoalExtension.addExecutor`、`LoopExtension.addExecutor`、两个模块的 `defaultExecutor(boolean)`，以及 runtime / scheduler 内对应的 executor 列表、claim、fallback、invoke 分支。`GoalOutcome` / `LoopOutcome` 仍作为各模块内部的调度结局保留（是否继续公开另行核对），不再由宿主构造。

### 3.7 完成点矩阵（保证 I1、I6）

| # | 情形 | 谁来处理 | 结局 | 领取的内容 |
|---|---|---|---|---|
| 1 | 引擎已关闭 / 会话已删除时投递 | `offer` | `CANCELLED(closed)` | 未领取 |
| 2 | 没有派发器认领、条目为 SKIP | `offer` | `DROPPED(unclaimed)` | 未领取 |
| 3 | 条目为 DROP、此刻不可派 | `offer` | `DROPPED(busy)` | 未领取 |
| 4 | 排队数超上限 | `offer` | `DROPPED(overflow)` | 未领取 |
| 5 | 派发时 `render` 返回 null | `pump` | `DROPPED(stale)`，接着看下一条 | 无内容 |
| 6 | 派发器抛异常 / 执行器拒绝 / 派发器已被移除 | `pump` | 退回队首，**不完成** | `onReturned` |
| 7 | 派发超时（宿主一直没调 `handle`） | 巡检 | 作废票据、退回队首，**不完成** | `onReturned` |
| 8 | 宿主拿着作废票据调 `handle` | InputPipeline 0d | 该次 `handle` 返回 `IGNORED`；条目状态不变 | — |
| 9 | 受理被拒 `BUSY` / `HITL_PENDING` | `onNotAdmitted` | REQUEUE 退回队首；DROP 为 `DROPPED(busy / hitl_pending)` | `onReturned` |
| 10 | 受理被拒 `NOT_OWNER` | `onNotAdmitted` | `DROPPED(rejected:not_owner)`；goal/loop 下一个节拍在持有节点重新投递 | `onReturned` |
| 11 | 受理被拒 `SCOPE_UNAVAILABLE` / `SESSION_NOT_FOUND` | `onNotAdmitted` | `DROPPED(rejected:<code>)`，打 WARN | `onReturned` |
| 12 | 受理被拒 `ENGINE_CLOSED` | `onNotAdmitted` | `CANCELLED(engine closed)` | `onReturned` |
| 13 | 装配结果是 `IGNORED` 或 `REPLY` | `onAssembled` | `DROPPED(ignored / reply)` | `onReturned` |
| 13a | 受理后二次校验失败（`stillValid` 为 false） | InputPipeline 0e | 释放占位，`DROPPED(stale)`；该次 `handle` 返回 `IGNORED` | `onReturned` |
| 14 | 拿到 `TASK` 后宿主放弃 | `AdmittedRequest.discard` | `CANCELLED(discarded)` | `onReturned` |
| 15 | 拿到 `TASK` 后一直没开流，占位到期 | 占位到期是否回调，**实现时确认**；不回调就由巡检检查「RUNNING 且从未开流」 | `CANCELLED(discarded)` | `onReturned` |
| 16 | 开流后、首次推理前失败或被停 | `afterRun` | `FAILED` / `CANCELLED(not_started)`，`isStarted()=false` | `onReturned`（R6） |
| 17 | 正常跑完 | `afterRun` | `COMPLETED` 或 `MAX_TURNS` | 已结算 |
| 18 | 跑到一半停下来等审批 | `afterRun` | `SUSPENDED` | 已结算 |
| 19 | 推理开始后被用户停止 | `afterRun` | `CANCELLED(stopped)` | 已结算 |
| 20 | 推理开始后出错 | `afterRun` | `FAILED` | 已结算 |
| 21 | 还在排队时用户停止（`INTERRUPT_ALL`） | `onSessionInterrupt` → `cancelQueued` | `CANCELLED(interrupted)` | 未领取 |
| 22 | 还在排队时 `/clear` | `ClearCommand` → `cancelQueued` | `CANCELLED(cleared)` | 未领取 |
| 23 | 删除会话 | `removeSession` → `cancelQueued`，再删掉该会话的收件箱 | `CANCELLED(removed)` | 未领取 |
| 24 | 引擎关闭 | `close()` | 全部 `CANCELLED(engine closed)`；派发中的作废票据 | 派发中的 `onReturned` |
| 25 | 调用方自己 `future.cancel`（goal 等待线程被中断） | `pump` 跳过 `result.isDone()` 的条目 | 已是取消状态，不再派发 | 未领取 |

用户停止时（第 21 行）对任务通知的效果与 deepseek `cancel({keepInbox:true})` 一致：结果仍在「未取回」里，不自己开一轮，等下一次用户输入在推理前送达。

### 3.8 配置与可观测

| 配置 | 位置 | 缺省值 | 说明 |
|---|---|---|---|
| `programHeadlessMaxThreads` | `HarnessEngine.Builder` | 64 | 无头执行的安全上限（守护缓存线程池；实际并发由 goal/loop 调度器约束）；超限按派发失败退回（R10） |
| `programDispatchTimeoutMs` | `HarnessEngine.Builder` | 30000 | 3.7 第 7 行（对齐现在的 `WAKE_SUBMIT_TIMEOUT_MS`） |
| `programSweepIntervalMs` | `HarnessEngine.Builder` | 2000 | 巡检间隔；只扫非空会话（R7）。0 = 关闭（仅测试用） |
| `programMaxQueuedPerSession` | `HarnessEngine.Builder` | 32 | 每会话排队上限（R14） |
| `taskCompletionDelivery` | `HarnessEngine.Builder` → TaskTalent | `WAKEUP` | 设成 `QUIET` 就不会自己开一轮 |
| `taskMaxConsecutiveWakes` | 同上 | 0（不限） | 建议宿主设成 3 |
| `taskCrossRound` | 同上 | true | 后台任务能否活过本轮；替代「有没有注册唤醒处理器」这个隐性开关 |

- **会话状态**：贡献 `program.pending`（排队条数）和 `program.active`（当前派发中或运行中的那条所属通道，没有则为 null）。宿主据此可以显示「后台排队中」。
- **日志**：投递、派发、退回、丢弃、作废票据、完成各打一条 DEBUG，统一前缀 `[Harness][program]`，带 session、channel、itemId#gen、结局。派发失败、派发超时和 `rejected:*` 丢弃打 WARN。
- **计数**：引擎上提供 `ProgramInboxStats`（offered、dispatched、requeued、staleTickets、returned、dropped 按原因细分、completed 按结局细分），给测评和监控用，标 `@Internal`。

### 3.9 兼容与迁移

| 接口 | 处理 | 影响 |
|---|---|---|
| `TaskWakeHandler`、`TaskTalent.addWakeHandler`、`HarnessHost.ATTR_TASK_REPORT` | **直接删除**（4.3.0 才加的，尚未发布） | soloncode 3 个 sink；`HarnessHostTaskWakeTest` 要重写 |
| `GoalExecutor`、`LoopExecutor`、两个 `addExecutor`、两个 `defaultExecutor(boolean)` | **直接删除**（DEC-2，相对 v4.2.0 不兼容） | 仓库内相关测试全部改为 ProgramInbox；soloncode `InjectedRoundChannelContractTest` 改断言 |
| `HostRun.isProgram()` | 签名不变；任务通知那一轮从 false 变成 true | 宿主可以删掉按通道写的特判 |
| `HarnessEngine.submitProgram`、`addProgramDispatcher` 以及 `inbox` 包 | 新增，`@Preview("4.2")` | 无 |
| `HarnessInput` 的票据字段 | 新增 `@Internal` 读写方法；不序列化、不进积压 | 无 |

**自己写宿主（不用 HarnessHost）的改法：**

```java
// 改前：三套注册，各自的返回约定不同，还要切线程等结果
engine.getTaskTalent().addWakeHandler("web", claim, (session, notice, report, locale) -> {
    CompletableFuture<Boolean> f = new CompletableFuture<>();
    pool.execute(() -> f.complete(mySubmit(HarnessInput.of(session, notice)
            .origin(InputOrigin.channel(TaskTalent.SOURCE_TASK_NOTICE)).locale(locale))));
    try { return f.get(30, TimeUnit.SECONDS); } catch (Exception e) { return false; }
});
goal.addExecutor("web", claim, (sid, prompt, locale) -> toGoalOutcome(runAndWait(sid, prompt, locale)));
loop.addExecutor("web", claim, (sid, prompt, locale) -> toLoopOutcome(runAndWait(sid, prompt, locale)));

// 改后：注册一个派发器，拿到的输入和用户输入走同一条路
engine.addProgramDispatcher("web", claim, in -> pool.execute(() -> {
    InputOutcome outcome = engine.handle(in);
    route(outcome);      // 就是处理用户输入的那个方法
}));
```

UPDATE_LOG 的 v4.3.0 接口变更对照表要补：`TaskWakeHandler` / `addWakeHandler` / `ATTR_TASK_REPORT` 已删除（不兼容）；`GoalExecutor` / `LoopExecutor` / `addExecutor` / `defaultExecutor(boolean)` 已删除（相对 v4.2.0 不兼容），统一改用 ProgramInbox；宿主需要展示程序轮时注册一个 `addProgramDispatcher`，无宿主展示需求时交给引擎无头执行。

---

## 4. 测试方案

### 4.1 测试工具

都放在 `solon-ai-harness-core/src/test/java/features/ai/harness/inbox/`，host、goal、loop 的测试通过 test-jar 复用。harness-core 的 pom 目前没有产出 test-jar，要加 `maven-jar-plugin:test-jar`。

**(1) `ScriptedChatServer`**：把 `TaskTalentBackgroundTest` 里的 HttpServer 写法（TaskTalentBackgroundTest.java:89-200）抽出来，参考 deepseek 的 `ScriptedAdapter`（D9）。按请求体关键词匹配应答规则，并记录每次请求。

```java
public final class ScriptedChatServer implements AutoCloseable {
    public interface Reply { void send(HttpExchange ex, String body) throws IOException; }

    private final HttpServer server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<Map.Entry<String, Reply>> rules = new CopyOnWriteArrayList<>();
    public final List<String> requests = new CopyOnWriteArrayList<>();
    private final CountDownLatch hanging = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    public ScriptedChatServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pool);                       // 挂起的请求不能挡住别的请求
        server.createContext("/", ex -> {
            String body = readBody(ex.getRequestBody());
            requests.add(body);
            for (Map.Entry<String, Reply> r : rules) {
                if (body.contains(r.getKey())) { r.getValue().send(ex, body); return; }
            }
            text("done").send(ex, body);
        });
        server.start();
    }

    /** 请求体里包含 keyword 时用 reply 应答（先注册的优先） */
    public ScriptedChatServer on(String keyword, Reply reply) { rules.add(new AbstractMap.SimpleEntry<>(keyword, reply)); return this; }

    public static Reply text(String content) { return (ex, body) -> sendText(ex, body, content); }      // 流式和非流式都支持，格式同 TaskTalentBackgroundTest
    public static Reply toolCall(String name, String argsJson) { return (ex, body) -> sendToolCall(ex, body, name, argsJson); }
    public static Reply error(int status) { return (ex, body) -> sendError(ex, status); }
    public Reply hang() {
        return (ex, body) -> {
            hanging.countDown();
            try { release.await(30, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            sendText(ex, body, "late");
        };
    }
    public void awaitHanging() throws InterruptedException { assertTrue(hanging.await(10, TimeUnit.SECONDS), "应有请求挂起"); }
    public void release() { release.countDown(); }
    public int count(String keyword) { return (int) requests.stream().filter(b -> b.contains(keyword)).count(); }

    public ChatConfig model() {
        ChatConfig c = new ChatConfig();
        c.setName("srv"); c.setModel("m"); c.setApiKey("test");
        c.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        return c;
    }

    @Override public void close() { release.countDown(); server.stop(0); pool.shutdownNow(); }
    // readBody / sendText / sendToolCall / sendError：从 TaskTalentBackgroundTest 搬过来
}
```

**(2) `RecordingDispatcher`**：记录派发出来的输入，两种模式。

```java
public final class RecordingDispatcher implements ProgramDispatcher {
    public final List<HarnessInput> dispatched = new CopyOnWriteArrayList<>();
    public final List<InputOutcome> outcomes = new CopyOnWriteArrayList<>();
    private final HarnessEngine engine;
    private final boolean autoRun;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    public volatile RuntimeException failNext;          // 下一次 dispatch 抛这个异常（3.7 第 6 行）

    public static RecordingDispatcher autoRun(HarnessEngine e) { return new RecordingDispatcher(e, true); }   // 派发后在另一线程上 handle 并跑完（call）
    public static RecordingDispatcher hold(HarnessEngine e) { return new RecordingDispatcher(e, false); }     // 只记录、不调 handle（3.7 第 7 行）

    @Override
    public void dispatch(HarnessInput in) {
        RuntimeException f = failNext;
        if (f != null) { failNext = null; throw f; }
        dispatched.add(in);
        if (autoRun) {
            pool.execute(() -> {
                InputOutcome o = engine.handle(in);
                outcomes.add(o);
                if (o.getKind() == InputOutcome.Kind.TASK) {
                    try { o.call(); } catch (Throwable ignore) { }
                }
            });
        }
    }
    public long count(String channel) { return dispatched.stream().filter(i -> channel.equals(i.getOrigin().getChannel())).count(); }
}
```

**(3) `InboxProbe`**：在 `ProgramInbox` 里加一个包内可见的 `snapshot(session)`，返回排队中的条目 id 和通道、派发中的条目、运行中的条目。测试通过 `HarnessFixtures.invoke` 反射读取，不对外开放。

**(4) 复用现有夹具**：`HarnessFixtures.builder(ws)`、`TaskTalentBackgroundTest` 的 `start / op / idOf / traceWithSink`、`HarnessHostContractTest` 的 `RecordingSink / ManualExecutor`、loop 的 `FakeJobManager`。

**(5) `Await.until(Supplier<Boolean>, long ms, String msg)`**：统一 20ms 轮询。现在 `HarnessHostTaskWakeTest` 和 `TaskTalentBackgroundTest` 各写了一份，借这次合并。

**(6) 测试钩子 `ProgramInboxTestHooks`（包内）**：① 关闭某类即时触发（offer / afterRun / handle 出口），用于证明巡检是兜底（A28）；② 在 `pump` 的「占位后、渲染前」和「渲染后、派发前」插入 `CountDownLatch`，把竞态窗口做成确定性的（A10、A23、B13）。做法类似 deepseek 用微任务顺序写竞态用例（`loop.spec.ts:1781`、`:1803`），Java 里只能靠显式门闩。

### 4.2 测试矩阵

**A. `ProgramInboxTest`（core，真引擎 + ScriptedChatServer）**

| ID | 场景 | 断言 | 对应 |
|---|---|---|---|
| A1 | 会话空闲时投递 | 派发恰好 1 次；future 为 COMPLETED；输入 `isProgram()` 为 true、`isCommandAware()` 为 false | I1、D1 |
| A2 | 用户这一轮挂起时投递 | 挂起期间派发 0 次；放行后恰好 1 次 | I4、D2 |
| A3 | 停在待审批时投递；然后只写审批决策、不续流 | 待审批期间派发 0 次；写完决策后派发 1 次（`handle` 出口 pump） | I4、R7 |
| A4 | 会话忙时先排一条用户积压，再投一条程序输入 | 续发顺序：用户那条在前 | I3 |
| A5 | 投递 p1、p2、p3（不合并） | 派发顺序 p1、p2、p3，一次只派一条 | I2、I3 |
| A6 | 同一合并键连续投 3 次（均在排队中） | 只派发 1 次；3 个调用方拿到同一个 future | D6 |
| A7 | 第一条 `render` 返回 null，第二条正常 | 第一条 `DROPPED(stale)`；第二条照常派发 | 3.7 第 5 行 |
| A8 | 派发器抛一次异常 | 条目退回队首、future 未完成、`onReturned` 调用 1 次；下一个触发点再派一次后成功 | 3.7 第 6 行、D3 |
| A9 | `hold` 模式，派发超时设为 200ms | 巡检作废票据、退回队首；可以再派 | 3.7 第 7 行 |
| A10 | 设 REQUEUE 和设 DROP，各在宿主调 `handle` 之前被用户输入抢先 | 用户输入先受理；REQUEUE 退回队首；DROP 为 `DROPPED(busy)`；`onReturned` 都被调用 | 3.7 第 9 行、R1 |
| A11 | 派发器拿到 TASK 后 discard | `CANCELLED(discarded)`，`onReturned` 调用，会话恢复空闲 | 3.7 第 14 行、R12 |
| A12 | 排队 2 条时用户停止 | 2 条都 `CANCELLED(interrupted)`；派发 0 次 | 3.7 第 21 行 |
| A13 / A14 / A15 | `/clear`、删除会话、引擎关闭 | 全部完成为 CANCELLED；关闭后再投递立刻拿到已完成的 future | 3.7 第 22-24 行 |
| A16 | 没有派发器，条目设 SKIP | 投递当场 `DROPPED(unclaimed)`，队列为空 | R4 |
| A17 | 没有派发器，条目设 RUN_HEADLESS | 引擎自己在后台跑完；服务端收到 1 次请求 | 3.2 |
| A18 | 两个派发器，认领条件不同 | 按会话 id 路由到对应派发器 | 3.2 |
| A19 | 排队中调用方 `future.cancel` | 被跳过，派发 0 次 | 3.7 第 25 行 |
| A20 | SERVER 模式下本节点不持有归属（写法参考 `HarnessServerModeTest`） | `handle` 拒绝 `NOT_OWNER`，`DROPPED(rejected:not_owner)`；没有开轮 | I5、R8 |
| A21 | 结局映射：正常结束、回合用尽、等审批、出错、用户停止 | 分别为 COMPLETED、MAX_TURNS、SUSPENDED、FAILED、CANCELLED；`getSucceededTools` 正确；`isStarted()` 为 true | 3.3 |
| A22 | 引擎静默判定 | 收件箱有排队 / 派发中 / 运行中的条目时 `isQuiescent()` 为 false | 第 2 节 |
| A23 | 派发超时被巡检退回后，宿主才拿着旧票据调 `handle` | 旧票据 `handle` 返回 `IGNORED`；条目只开轮 1 次 | R5、I7 |
| A24 | 宿主遇 `ENGINE_CLOSED` 换新引擎重试 | 新引擎上 `handle` 返回 `IGNORED`，不开轮；旧条目 CANCELLED | R5 |
| A25 | 开流后、首次推理前抛错（模型服务 500 前的装配异常）；以及开流后立刻用户停止 | `isStarted()=false`；`onReturned` 调用 1 次 | R6、I6 |
| A26 | `scopeRequired` + 作用域解析器按主体解析；无头派发 | 输入自动带会话主体，正常开轮，不被 `SCOPE_UNAVAILABLE` 拒绝 | R9 |
| A27 | DROP 条目投递时会话有用户积压 | 当场 `DROPPED(busy)`；队列为空；调用方不阻塞 | R11 |
| A28 | 巡检兜底：关闭所有即时触发（测试钩子），只留巡检 | 巡检间隔内派发；关闭巡检（`programSweepIntervalMs=0`）则不派发——证明巡检是唯一兜底 | R7 |
| A29 | 用户积压里的最后一条是命令（REPLY），积压插件收口晚于 `handle` 返回 | 程序条目最终被派发（`handle` 出口 pump 或巡检） | R7 |
| A30 | 连续投递 40 条不同合并键 | 第 33 条起 `DROPPED(overflow)`；打 WARN | R14 |
| A31 | `ProgramRoundInterceptor` 与 TaskTalent 拦截器顺序 | `TaskNoticeEvent` 推出时条目已 `started` | 3.3 (4) |

**B. TaskTalent（加到 `TaskTalentBackgroundTest`，替换 761-881 行的 4 个唤醒用例）**

| ID | 场景 | 断言 | 对应 |
|---|---|---|---|
| B1 | 空闲时任务结束 | 派发 1 次，通道 `task_notification`；本轮推理前推出 `TaskNoticeEvent`，报告与正文一致 | D5、3.5 |
| B2 | 设 QUIET | 派发 0 次；下一轮推理前送达 | D5 |
| B3 | 最多连续唤醒 2 次，没有用户输入时连续 3 个任务结束 | 派发 2 次；第 3 个留到下一轮推理前送达 | D5 |
| B4 | 预算用完后来一条用户输入，再有任务结束 | 计数清零，又会派发 | D5 |
| B5 | 预算用完后，下一轮只领取了插件通知 | 计数不清零 | D5 |
| B6 | 会话忙时任务结束（已排队），模型在本轮 `task_wait` 把结果取走 | 本轮结束时 `render` 返回 null，`DROPPED(stale)`；派发 0 次 | D5 撤回 |
| B7 | 会话忙时 3 个任务先后结束 | 只有 1 条待派发；派发出去的通知里有 3 个 task_id | 合并键 |
| B8 | 派发后受理被拒（被抢先） | 结果退回「未取回」（`onReturned`）；下一轮推理前送达，不丢 | 3.5 |
| B9 | 本轮结束后用户停止，任务随之停下 | 派发 0 次（沿用原 842-870 行的断言） | 原有口径 |
| B10 | `/clear` | 派发 0 次（沿用原 876 行起的断言） | 原有口径 |
| B11 | 自激：每个被唤醒的轮次都启动一个新任务；最多连续唤醒 3 次 | 总共派发 3 次就停下，服务端请求数有上限 | D5 |
| B12 | 通知轮运行中、最后一次推理之后又有任务完成 | 本轮结束后再派发 1 条新通知，含新任务的结果（不被并进运行中的条目） | R2 |
| B13 | 会话忙时任务完成，且完成线程与本轮 `afterRun` 赛跑（循环 500 次） | 每次最终都恰好送达一次（推理前送达或下一条通知），没有滞留到下一次用户输入的 | R3 |
| B14 | 通知轮开流后、首次推理前失败 | 结果退回「未取回」，下一条通知或下一轮推理前送达；`TaskNoticeEvent` 不推出 | R6 |
| B15 | 引擎关闭过程中任务被取消而结束 | 不投递，派发 0 次 | R15 |
| B16 | 模型 `task_stop` 结束的任务 | 结果随 `task_stop` 返回，之后不再出现在任何通知里 | D5 `job_kill` |

**C. 宿主（`HarnessHostProgramRunTest`，替换 `HarnessHostTaskWakeTest`）**

| ID | 场景 | 断言 |
|---|---|---|
| C1 | 开着 `programRuns`，任务结束 | `sink.started` 里那一轮 `isProgram()` 为 true、`getProgramChannel()` 为 `task_notification`；`admitted` 能收到 |
| C2 | goal/loop 的轮次 | 同 C1，通道分别为 goal、loop |
| C3 | `programRuns(false)` | 宿主一轮都没开；goal 在后台跑完（服务端收到请求） |
| C4 | 设了 `wrap(tenant, r)` | 派发线程上能读到租户上下文 |
| C5 | 宿主用 `ManualExecutor` | `dispatch` 不阻塞调用线程；`runNext` 之后才开轮 |
| C6 | 宿主执行器拒绝任务 | 条目退回队首，后面能补派 |
| C7 | 结构守卫 | host 里不再出现 `wakeForTasks`、`runProgram`、`ATTR_TASK_REPORT`（`HarnessStructureGuardTest` 加一条） |

**D. goal（`GoalInboxRoundTest`）/ E. loop（`LoopInboxRoundTest`）**

| ID | 场景 | 断言 |
|---|---|---|
| D1 | 没注册执行器 | 每轮都走收件箱；迭代次数加 1；`GoalOutcome` 的证据和 Token 来自 `RoundResult` |
| D2 | API 结构守卫 | `GoalExecutor`、`addExecutor`、executor claim/fallback 分支均不存在；goal 每轮只走 ProgramInbox |
| D3 | 会话忙（含有用户积压） | 投递当场 `DROPPED(busy)`，结局 skip，迭代次数不变，goal 线程不阻塞，5 秒后再排 |
| D4 | 派发前目标被暂停 | `render` 返回 null，结局 skip |
| D5 | 本轮 FAILED | 进入分级熔断，错误计数加 1 |
| D6 | 本轮 SUSPENDED 或 CANCELLED | 结局 skip，不算一轮 |
| D7 | 时间预算到了 | 收尾那一轮也走收件箱 |
| D8 | 200 个会话、`roundConcurrency=4` | 同一时刻正在运行的 goal 轮次不超过 4 |
| D9 | 等待结果时调度器 `stopAll` | 等待线程被中断，future 被取消，条目被跳过 |
| D10 | 会话有跨轮后台任务在跑 | goal 跳过本轮；任务通知轮跑完后 goal 才继续 |
| D11 | goal 轮开流后、首次推理前失败 | 结局 skip（`not_started`），不计入分级熔断 |
| E1 | 同一 loop 任务在会话忙时连续触发 5 次 | 只派发 1 次 |
| E2 | 一次性任务执行完 | 任务被注销（沿用 LoopScheduler.java:566 的断言） |
| E3 | 本轮 FAILED | 错误退避生效 |
| E4 | 派发前任务被禁用 | `render` 返回 null，结局 skip |

**F. 契约与结构**

| ID | 内容 |
|---|---|
| F1 | `HarnessPackageBoundaryTest` 登记 `inbox` 包，且该包不依赖 host、goal、loop |
| F2 | 仓库里不再出现 `TaskWakeHandler` 符号（结构守卫，grep 源码） |
| F3 | soloncode `InjectedRoundChannelContractTest`：改为断言每个入口都调了 `programRuns(...)`，不再断言 `GoalExecutor` 签名 |
| F4 | soloncode `WebHostSinkTaskReportTest`：任务报告来自 `TaskNoticeEvent`，不再来自输入属性 |

### 4.3 代表性用例代码

**A2：会话忙时不派发，本轮结束后恰好派发一次**

```java
@Test
void busySessionDispatchesExactlyOnceAfterRun() throws Throwable {
    server.on("u-hang", server.hang());
    HarnessEngine engine = engine();
    AgentSession s = engine.getSession("s1");
    RecordingDispatcher d = RecordingDispatcher.autoRun(engine);
    engine.addProgramDispatcher("test", null, d);

    InputOutcome user = engine.handle(HarnessInput.of(s, "u-hang"));
    Disposable run = user.stream().subscribe();
    server.awaitHanging();

    CompletableFuture<RoundResult> f = engine.submitProgram(s,
            ProgramRound.of("loop", () -> Rendered.of(HarnessInput.ofProgram(s, "p1", "loop"))));
    Thread.sleep(200);
    assertEquals(0, d.dispatched.size(), "会话忙时不派发（I4）");

    server.release();
    RoundResult r = f.get(10, TimeUnit.SECONDS);
    assertEquals(RoundResult.Reason.COMPLETED, r.getReason());
    assertEquals(1, d.dispatched.size(), "本轮结束后恰好派发一次（D2）");
    assertTrue(d.dispatched.get(0).isProgram());
    run.dispose();
}
```

**A8：派发器抛异常，条目退回队首，之后补派**

```java
@Test
void dispatcherFailureReturnsItemToFront() throws Throwable {
    HarnessEngine engine = engine();
    AgentSession s = engine.getSession("s1");
    RecordingDispatcher d = RecordingDispatcher.autoRun(engine);
    d.failNext = new IllegalStateException("boom");
    engine.addProgramDispatcher("test", null, d);

    CompletableFuture<RoundResult> f = engine.submitProgram(s,
            ProgramRound.of("loop", () -> Rendered.of(HarnessInput.ofProgram(s, "p1", "loop"))));
    assertFalse(f.isDone(), "派发失败不完成 future");
    assertEquals(1, InboxProbe.queued(engine, s).size(), "退回队首");

    // 下一个触发点：任意一轮结束
    engine.handle(HarnessInput.of(s, "hello")).call();
    assertEquals(RoundResult.Reason.COMPLETED, f.get(10, TimeUnit.SECONDS).getReason());
    assertEquals(1, d.count("loop"));
}
```

**B3：连续唤醒用完后降级为下一轮推理前送达**（加在 `TaskTalentBackgroundTest`，复用它的 `start / op / idOf / traceWithSink`）

```java
@Test
public void wakeBudgetDegradesToNextRound() throws Throwable {
    HarnessEngine engine = engineBuilder(new ConcurrentHashMap<>()).taskMaxConsecutiveWakes(2).build();
    TaskTalent talent = engine.getTaskTalent();
    RecordingDispatcher d = RecordingDispatcher.autoRun(engine);
    engine.addProgramDispatcher("test", null, d);

    AgentSession parent = engine.getSession("s1");
    for (int i = 1; i <= 3; i++) {
        ReActTrace trace = boundTrace(parent);                       // 每个被唤醒的轮次各自一条 trace
        String id = idOf(start(talent, trace, "call-" + i, op(i, "fast-task-" + i), ws.toString()));
        talent.getInterceptor().onAgentEnd(trace);                    // 本轮结束，任务跨轮继续
        final int expect = Math.min(i, 2);
        Await.until(() -> d.count(TaskTalent.SOURCE_TASK_NOTICE) == expect && engine.isIdle(parent), 10_000,
                "第 " + i + " 个任务结束后的派发次数");
    }
    Thread.sleep(300);
    assertEquals(2, d.count(TaskTalent.SOURCE_TASK_NOTICE), "预算用完后不再自己开一轮（D5）");

    // 下一轮（用户输入）推理前送达第 3 个结果
    ReActTrace next = boundTrace(parent);
    talent.getInterceptor().onAgentStart(next);
    talent.getInterceptor().onReasonStart(next, new StringBuilder());
    ChatMessage last = lastOf(next.getWorkingMemory().getMessages());
    assertTrue(isNotice(last) && last.getContent().contains("<result_status>success</result_status>"), String.valueOf(last));
}
```

**B6：`task_wait` 已取走结果，已排队的通知不再派发**

```java
@Test
public void collectedResultDropsQueuedNotice() throws Throwable {
    HarnessEngine engine = engine(new ConcurrentHashMap<>());
    TaskTalent talent = engine.getTaskTalent();
    RecordingDispatcher d = RecordingDispatcher.autoRun(engine);
    engine.addProgramDispatcher("test", null, d);
    AgentSession parent = engine.getSession("s1");

    // 父代理这一轮挂起，会话一直是忙的
    InputOutcome user = engine.handle(HarnessInput.of(parent, "slow-task parent"));
    Disposable run = user.stream().subscribe();
    assertTrue(slowArrived.await(10, TimeUnit.SECONDS));

    ReActTrace trace = traceOf(parent);
    String id = idOf(start(talent, trace, "call-a", op(1, "fast"), ws.toString()));
    Await.until(() -> InboxProbe.queued(engine, parent).size() == 1, 10_000, "任务结束后通知已排队");

    assertTrue(talent.taskWait(id, 1_000, "s1", null).getContent().contains("<status>completed</status>"), "模型主动取走结果");
    releaseSlow.countDown();
    Await.until(() -> engine.isIdle(parent), 10_000, "本轮结束");

    assertEquals(0, d.count(TaskTalent.SOURCE_TASK_NOTICE), "派发时渲染为空，直接丢弃（D5 撤回）");
    assertTrue(InboxProbe.queued(engine, parent).isEmpty());
    run.dispose();
}
```

**S1：投递和本轮结束赛跑（专门打「唤醒丢失」）**

```java
@Tag("stress")
@Test
void offerRacingAfterRunNeverLosesWake() throws Throwable {
    HarnessEngine engine = engine();
    RecordingDispatcher d = RecordingDispatcher.autoRun(engine);
    engine.addProgramDispatcher("test", null, d);
    int rounds = 2_000;
    for (int i = 0; i < rounds; i++) {
        AgentSession s = engine.getSession("race-" + i);
        InputOutcome user = engine.handle(HarnessInput.of(s, "u"));
        CyclicBarrier go = new CyclicBarrier(2);
        CompletableFuture<CompletableFuture<RoundResult>> offered = CompletableFuture.supplyAsync(() -> {
            await(go);
            return engine.submitProgram(s, ProgramRound.of("loop", () -> Rendered.of(HarnessInput.ofProgram(s, "p", "loop"))));
        });
        CompletableFuture<Void> ran = CompletableFuture.runAsync(() -> { await(go); callQuietly(user); });
        ran.get(10, TimeUnit.SECONDS);
        RoundResult r = offered.get(10, TimeUnit.SECONDS).get(10, TimeUnit.SECONDS);   // 唤醒丢了就会在这里超时
        assertEquals(RoundResult.Reason.COMPLETED, r.getReason(), "第 " + i + " 次");
    }
    assertEquals(rounds, d.dispatched.size(), "不丢也不重复");
}
```

### 4.4 从 deepseek-harness 移植的竞态用例

只移植与我们模型对得上的部分；每条写明对应的 deepseek 用例，便于两边行为对照。

| 我们的用例 | deepseek 用例 | 场景 | 我们的期望 |
|---|---|---|---|
| P1 | `cancel.spec.ts:179` cancel keepInbox 退回领取、不唤醒 | 任务通知轮已受理、首次推理前用户停止 | 结果退回「未取回」；不自己再开一轮；下一次用户输入推理前送达 |
| P2 | `cancel.spec.ts:234` 中止到空闲之间到达的唤醒被锁存 | 用户停止、`afterRun` 尚未执行时投递 goal 条目（REQUEUE 变体） | 停止收口后派发恰好 1 次；说明：`INTERRUPT_ALL` 只清「停止时已在队」的条目，之后投递的正常处理 |
| P3 | `cancel.spec.ts:326`、`:347` 拆除开始后不锁存、不启动 | 引擎 `close()` 进行中投递 | 立即 CANCELLED，派发 0 次 |
| P4 | `loop.spec.ts:1781` 相邻微任务里先用户后插件，两轮依次执行 | 同一时刻用户输入 + 程序投递 | 用户轮先跑，程序轮随后；不并发 |
| P5 | `loop.spec.ts:1803` 会话监听器里在出队后的投递进入下一轮 | 在宿主 `afterRun` 回调里投递 | 本轮结束的 pump 派发它（回调先于收敛点 pump） |
| P6 | `inbox-settlement.spec.ts:136` 请求准备失败也在 step start 结算 | 首次推理已开始、随后模型请求失败 | `isStarted()=true`，不 `onReturned`（结果已在上下文中，不重发） |
| P7 | `contract-regressions.spec.ts:100` 工具步中止后上下文停放到下次唤醒 | 会话被停止后任务完成 | 按原有口径不报（随停止而停）；未受停止影响的任务正常投递 |
| P8 | `tool-jobs.spec.ts:869`、`:882`、`:949` 唤醒预算 | 同 B3-B5 | 同 B3-B5 |
| P9 | `tool-jobs.spec.ts:899`、`:923` 自己的拆除不唤醒、不注入 | 同 B15 | 同 B15 |
| P10 | `tool-jobs.spec.ts:1133` 超时的 wait 只撤回自己的领取 | `task_wait(id=A)` 超时时另一任务 B 完成 | 通知只含 B；A 的结果不受影响 |
| P11 | `goal-round-driver.spec.ts:301` 预约在 pre-step 前被取消 → 暂停并丢弃 | goal 条目已渲染、宿主 `handle` 前用户暂停 goal | 受理后二次校验失败 → `DROPPED(stale)`，不开轮，不计迭代（矩阵第 13a 行） |
| P12 | `goal-round-driver.spec.ts:442` 人类输入排在预约后面时预约变为过期 | goal 条目派发中，用户输入到达 | 用户先受理；goal 条目受理被拒 → `DROPPED(busy)` |
| P13 | `goal-round-driver.spec.ts:482` 下游 hook 之后再校验 revision | goal revision 在渲染后、开轮前变化 | 见 P11 同一处理 |
| P14 | `execution.spec.ts:37` 重启后复用仍在队的投递而不是新建副本 | 不移植：收件箱不持久化；重启后由 goal/loop 索引重新投递 | — |

P11 / P13 对应 R16：渲染在派发前，渲染之后、开轮之前 goal 状态可能变化。deepseek 在 pre-step 做第二次校验；我们用 `Rendered.stillValid(...)` 在受理之后、装配之前再判一次（3.3 (3) 的 0e）。

---

## 5. 测评

### 5.1 正确性门槛（每次运行都要满足，任何一项不满足都算失败）

| 指标 | 采集方式 | 门槛 |
|---|---|---|
| 唤醒丢失：条目最终没派发也没完成 | 压测结束后 `InboxProbe` 无残留，所有 future 都已完成 | 0 |
| 重复派发：同一 itemId 派发 2 次以上 | `RecordingDispatcher` 按 itemId 统计 | 0（退回队首后的重派不算，靠事件日志区分） |
| 同一会话同时跑多轮 | 每个会话的运行区间（包一层流，记录 open/finish 时间）两两不重叠 | 0 次重叠 |
| 程序输入插到用户积压前面 | 按会话比较受理顺序 | 0 |
| 待审批期间派发出去 | 派发时刻会话 `hasPendingHitl` | 0 |
| future 悬挂 | 压测结束 30 秒后仍未完成的 future | 0 |
| 线程泄漏 | 引擎关闭后 `program-headless-*`、`program-sweep` 线程数 | 0 |
| 领取内容丢失（I6） | 任务结果对账：每个已结束任务的结果恰好出现在一次模型请求里，或仍在「未取回」里（从 `ScriptedChatServer.requests` 抽取 task_id） | 0 |
| 作废票据开轮（I7） | `staleTickets` 计数对应的 `handle` 结局全是 `IGNORED`，且没有对应的 OPEN 事件 | 0 |
| 用户输入被程序条目延后（I3） | 会话无运行流、无用户积压时提交的用户输入，结局为 `DEFERRED` 的次数 | 0 |

### 5.2 并发压测（`@Tag("stress")`，CI 每晚跑，本地按需跑）

现在的 pom 没有按 tag 分组。要在 harness-core、host 的 surefire 配置里加 `<excludedGroups>stress,perf</excludedGroups>`，再加一个 `stress` profile 只跑带该 tag 的。命令：`mvn -pl solon-ai-harness-core test -Pstress`。

| 场景 | 负载 | 检查什么 |
|---|---|---|
| S1 投递和本轮结束赛跑 | 2,000 个会话，每个会话一次赛跑 | 5.1 全部 |
| S2 混合负载 | 100 个会话 × 每个 50 个后台任务（完成时间随机 0-200ms）+ 随机用户输入（每会话 20 条）+ 随机停止（5%）+ 随机 `/clear`（1%） | 5.1 全部；完成的结局数加上未派发的通知数，等于任务结束次数 |
| S3 goal 并发 | 200 个会话的 goal，`roundConcurrency=4`，每轮 50-150ms | 同时运行数不超过 4；每个 goal 的迭代次数单调增加 |
| S4 负载下关闭引擎 | S2 跑到一半时 `shutdown` | 所有 future 在 5 秒内完成；没有线程泄漏 |
| S5 派发器故障注入 | 宿主派发器 10% 抛异常、5% 不调 `handle`、5% 延迟到派发超时之后才调 `handle` | 最终全部派发出去或被取消；退回队首次数与注入次数对得上；延迟的那些全部是作废票据（I7） |
| S6 用户与程序争抢 | 50 个会话，每个同时跑密集用户输入（间隔 0-50ms）与任务完成、goal 节拍 | 5.1 全部；用户输入从不因程序条目而 `DEFERRED`；任务结果对账为 0 丢失 |

**检查器**：所有事件（投递、派发、受理、完成、开流、结束）记进一个无锁事件日志 `ConcurrentLinkedQueue<Event>`，压测结束后统一检查。

```java
static void checkInvariants(List<Event> log) {
    Map<String, List<Event>> bySession = log.stream().collect(groupingBy(e -> e.sessionId));
    for (List<Event> es : bySession.values()) {
        assertNoOverlap(es, Event.Type.OPEN, Event.Type.FINISH);         // I2
        assertUserBeforeProgram(es);                                     // I3
        assertNoDispatchWhileHitl(es);                                   // I4
    }
    assertEachItemCompletedOnce(log);                                    // I1
}
```

### 5.3 性能测评（`@Tag("perf")`，测量方法照搬 D10）

**测量方法**：

- 每个场景在全新 JVM 里跑：surefire `forkCount=1`、`reuseForks=false`，或用 exec 启动子进程。
- 先预热 3 轮，再测 5 个样本，取中位数。
- 报告里写上 CPU 型号、核数、操作系统、JDK 版本。
- 预算写成测试类里的常量，**不允许用系统属性覆盖**。
- 失败时整组重跑一次；两次都超预算才算回退。

| 指标 | 定义 | 初始预算（M6 在参考机上校准后定死） |
|---|---|---|
| P1 空闲派发延迟 | 从调 `submitProgram` 到派发器收到输入，P99 | ≤ 5 ms |
| P2 收尾派发延迟 | 从 `afterRun` 开始到下一条派发，P99 | ≤ 10 ms |
| P3 空调用开销 | 会话没有排队条目时调一次 `pump`，中位数 | ≤ 2 µs |
| P4 每条排队条目的内存 | 排 10k 条前后堆内存差值 ÷ 10k | ≤ 2 KB |
| P5 吞吐 | 1,000 个会话各排 10 条，无头模式、模型即时应答，全部完成的耗时 | 不劣于旧路径（goal 缺省执行器）的 1.1 倍 |
| P6 线程占用 | 稳态下 harness 新增的线程数 | 不超过「goal 并发 + loop 并发 + 1（巡检线程）」，且不超过 `programHeadlessMaxThreads` + 1 |

P5 的旧路径基线在 M1 之前用当前代码测一次存档，用来对照。

### 5.4 新旧对照测评

同一份脚本化场景，分别用旧路径（`TaskWakeHandler` + 执行器）和新路径各跑一遍：

| 场景 | 旧路径（预期） | 新路径（预期） | 对比的指标 |
|---|---|---|---|
| T1 空闲时 1 个任务结束 | 开 1 轮 | 开 1 轮 | 轮次数、模型请求数一致 |
| T2 会话忙时 3 个任务结束，本轮内被 `task_wait` 取走 | 取决于时序，可能多开一轮空通知 | 0 次额外轮次 | 多余的轮次数 |
| T3 被唤醒的轮次又启动任务（自激） | 一直开下去 | 到上限就停 | 模型请求总数 |
| T4 唤醒时会话正好在受理用户输入 | 唤醒回调阻塞 worker 线程，最多 30 秒 | 不阻塞 | 线程被阻塞的最长时间 |
| T5 goal 跑 3 轮 | 3 轮 | 3 轮 | 迭代次数、Token 统计一致 |
| T6 宿主接入代码 | 3 套注册 + 3 处 sink 特判 | 1 个派发器 + 0 处特判 | soloncode 改动行数（`git diff --stat`） |

结果填进本文档附录 B「对照结果」。

### 5.5 端到端回放（soloncode，打通引擎和宿主的契约层）

在 `WebEventMapperTaskTest`、`WebHostSinkTaskReportTest` 的基础上加 4 条脚本：

- 空闲时任务结束：前端收到「用户输入（来源 task_notification）→ 一张 `task.notice` 卡片 → 回答」，顺序正确。
- 会话忙时任务结束：不单独开一轮，卡片出现在当前这一轮里。
- 用户停止：不出现通知卡片。
- goal 跑 3 轮：前端每轮都收到来源为 goal 的用户输入事件。

### 5.6 真实模型冒烟（不进 CI）

照 `HarnessEngineLlmIT` 的写法加一个 `ProgramInboxLlmIT`，人工检查 3 件事：通知那一轮模型能正确引用 task_id；goal 的完成复核正常；自激场景在上限处停下。结果记在 PR 描述里。

---

## 6. 里程碑

### 6.1 执行记录：M1 核心首批

- 改动前定向基线：`HarnessPackageBoundaryTest`、`TaskTalentBackgroundTest` 共 22 例通过；未采集全量基线和 P5 性能基线。
- 已实现 core 投递 API、待派发 FIFO 与合并、忙时跳过和用户优先、一次性票据、无头执行、超时与退回、请求级结果收口。实装使用引擎持有的会话工作表和请求级推理/终态观察器，而非草案里的会话属性 Box 和 `ProgramRoundInterceptor`；不回读会话当前 trace，避免拿到后一轮的数据。
- 实装的 `REQUEUE` 仅对可恢复拒绝和派发故障重试，总计最多三次；每次尝试单独结算退回，`DROP` 不重试。运行中的模型或工具仍靠协作取消，不能保证强制停止阻塞中的调用。
- 定向验证：core 38 例、host 20 例通过，其中 `ProgramInboxTest` 10 例，覆盖无头响应、用户抢先受理、FIFO、排队合并、过期票据与有界重试等。
- 当时尚未达到 M1 完成门槛，且未切换 M2/M3。后续验证与迁移见下节。

### 6.2 执行记录：TaskTalent / HarnessHost 已切换

- 补上停止与渲染交错、`/clear` 作废票据、删除会话后旧请求不能开流，以及关闭巡检后 200 次用户请求放弃与程序投递并发测试。`ProgramInboxTest` 共 14 例通过；这不是完整 S1/S5 压测。
- `TaskTalent` 经内部桥接投递，未放宽包依赖检查。报告与首次推理绑定，未到结算点则退回；当前轮送达与通知开轮统一推送 `TaskNoticeEvent`。删除任务专用唤醒处理器及宿主报告属性，`HarnessHost` 经自己的执行器异步进入现有提交链路。goal / loop 生产者及旧执行器保持不变。
- 定向 Maven reactor 验证共 95 例通过（core 57、host 38），包括本地假模型驱动真实 `task_start`，让子任务在父轮结束后完成，再验证宿主收到程序轮次上的 `TaskNoticeEvent`。
- 当时尚未迁移 goal / loop；M4/M5 与后续风险加固见下节。

### 6.3 执行记录：Goal / Loop 迁移与生命周期加固

- 删除 `GoalExecutor` / `LoopExecutor` 及扩展注册、claim、fallback 和 host `ProgramResult` 适配；两类生产者现在都向 `ProgramInbox` 投递，宿主仅保留单个通用 `ProgramDispatcher`。保留 goal 调度器的单节拍、并发门槛、间隔、归属与恢复；保留 loop 的 job 节拍、任务合并、退避和一次性任务语义。忙时按 DEC-4/5 跳过；loop 无会话不创建。
- 全仓确认 `GoalExecutor`、`LoopExecutor`、`addExecutor`、`defaultExecutor` 生产调用点均已删除；`GoalOutcome` 留作 goal 包内结算结果且仍 public（Host 目前的证据工具测试仍引用它），`LoopOutcome` 包内化。按用户关于工厂对称性的建议新增 `HarnessInput.ofUser(...)`，保留 4.2.0 已发布的 `of(...)` 作为兼容别名，不改变普通输入语义。
- ProgramInbox 源码审查发现的 10 个风险中修复了 1-7、9、10：锁序、RENDERING/CLAIMED 超时收口、late ownership 释放、通知正文写入后才结算、带票据的输入不得被 STEER 抢先消费、流初始化失败回调收尾、无效装配不污染用户状态、取消队列项不占重试容量、超时回调按会话隔离。Finding 8 的 Host `prepare` 过期终态通过 request-level `ProgramRequestState` 读取并只取消对应 run，不用 session 级取消代数；latch 测试断言仅一次 CANCELLED、零模型调用、其后用户轮成功。
- 新增 `ProgramInboxTest` 回归共 26 例，含渲染阻塞、remove/shutdown、ownership、addMessage 失败、STEER、流初始化错误、用户选择隔离、重试容量和跨会话超时回调。另新增 `ProgramInboxRaceStressTest`：2000 次用户放弃与程序投递竞态，运行通过。
- 定向验证：core 69 例、goal 257 例、loop 117 例通过；Host 核心集合 52 例通过（含新的 `prepare` 占位超时端到端用例及 12 个结构守卫），另有任务通知/结构守卫 16 例通过。Host 全套 101 例中曾有 `HarnessHostLifecycleTest.streamCancelledDuringAdmissionStopsTheRun` 单例时序失败，单独重跑通过，属于非确定性失败；应在CI重跑观察。
- `mvn -o -pl solon-ai-harness-host -am clean compile` 通过。上游全量 `-am test` 不适合作为本次验收：会执行模型集成测试并依赖外部服务；定向分模块测试用于隔离本次改动。Loop `runNow` 的零延迟 job 可能在任务加入 sessionTasks 前触发，现已调整为先发布任务再注册 job；loop 全套 117 测试通过。
- M6 尚未完成：当前完成的是 2000 轮 S1 风格的 offer/discard 竞态用例，不是方案中的 S2-S6 混合负载；尚未测 P1-P6 性能数值、旧路径基线或新旧 T1-T6 对照。
- M7 本仓库文档已更新 core / host / goal / loop README 与 `UPDATE_LOG.md`；另新增 `HarnessInput.ofUser(...)` 对应 `ofProgram(...)`，保留已发布的 `of(...)` 兼容用法。删除 GoalExecutor / LoopExecutor 的对照行按 v4.2.0 兼容口径记录。
- 这一阶段结束时尚未复跑完整 Host 套件。复跑结果和 M6 首批测评见 §6.4；下游 soloncode 和真实模型回放仍未执行。

### 6.4 执行记录：M6 首批压力、故障与性能取样

| 场景 | 实测结果 | 覆盖边界 |
|---|---|---|
| S1 风格：投递与用户受理窗口释放交错 | 2,000 次通过，无漏派、重复派发或 future 未结算 | 用户轮使用 `discard`，不是实际推理的 `afterRun` |
| S2 子集：多会话排队 | 8 个会话各 12 条，共 96 条程序输入；逐会话验证 FIFO，全部 future 收口，无派发残留 | 用户轮持有窗口，程序条目模拟通知；未运行真实 `task_start`、随机停止和 `/clear` 混合负载 |
| S3 子集：Goal 调度并发 | `GoalSchedulerTickTest` 以 200 个活跃 Goal 验证共用一个节拍，派发并发峰值不超过 4 | 在派发器入口探测并发，不测带模型执行的混合负载 |
| S4 子集：有排队项、派发回调在途或模型执行时关闭 | 10 个待派发 future 和关闭后的新投递均以 `closed` 收口；两个会话分别处于派发回调和队列中，关闭后均收口，派发回调放行后线程退出；另用本地 HTTP 模型请求验证执行中的程序轮关闭为 `CANCELLED`，活动计数归零、会话与 admission 均释放 | 不是完整 JVM 线程泄漏/长期重复关闭测试 |
| S5 子集：派发故障 | 持续拒绝达到 3 次尝试后终止，每次归还一次；另在 8 个会话注入首轮拒绝或未调用 `handle`，重派成功，迟到票据均返回 `IGNORED` | 固定故障顺序，无需随机化；不是 5.2 的全量故障负载 |
| S6 子集：真实后台任务跨轮结果混合交付 | 单会话 8 个真实本地 HTTP 子任务跨父轮完成；全成功批次合并一次；混合批次验证部分结果通知和后续用户轮收取余项，逐 task_id 对账事件、消息与终态 | 未覆盖多会话随机输入、运行中 stop 和 goal 节拍；本地模型请求由一个子任务线程串行放行，测的是批量通知/对账，不测任务吞吐 |
| P6 子集：大量同时过期会话的巡检线程 | 8/32/128 会话对应的阻塞退回回调峰值为 8/32/64；352 会话饱和实验确认 64 worker 占满后，余下扫描被拒绝并可在后续周期重试、最终全部结算 | 未测饱和下重试延迟分布；默认 2 秒巡检时会话重试会再次执行 `onReturned`，工作者可能扩到活跃回调数两倍；仍受每引擎 64 上限保护 |

使用当前工作区源码的定向 Maven reactor **87 项运行，0 失败/错误、2 跳过**：core 38、goal 7、loop 26、host 16。加入饱和重试延迟五次重复样本后，core 的 `ProgramInboxSweepThreadTest` 与 `ProgramInboxTest` 合计 **35 项运行，0 失败/错误、2 跳过**。soloncode-cli 对照相关定向回归最新 **44 项运行，0 失败/错误、1 跳过**；Desktop 通知报告映射、Web事件链和统一 ProgramRuns 结构守卫均在该集合内。另一次单独 Host 全套 101 项通过。

巡检回调此前按会话用缓存池创建线程，有线性增长风险；已改为每引擎最多 64 个 worker（无等待队列，没空闲线程就拒绝本次扫描、下个周期重试），核心 worker 空闲 30 秒回收。受控负载验证 8/32/128 会话的峰值分别为 8/32/64；饱和测试验证 352 个 future 均能在释放后收口。默认 2 秒巡检小样本每引擎 4 会话时扩到 8 worker，反映超时回退期间相同扫描会再次处理；饱和队列重试延迟见附录 B，默认频率的长期/多引擎成本仍未测。执行中关闭和真实 TaskTalent 8 子任务通知对账通过。M7 下游：已调整 Web 去除旧 `ATTR_TASK_REPORT` 依赖并使程序通知仅由 `WebRunSink` 上屏；Desktop 现允许 task_notification 开轮、保持 loop 隐藏，新增对应 Host 契约测试。WorkspaceManager 删除旧 loop `defaultExecutor(false)` 及过时注释，通道架构测试改为校验 ProgramRuns，旧 JSON 属性测试改为 TaskNoticeEvent 映射测试。soloncode-cli 定向回归（`WebHostSinkTaskReportTest`、`WebHostFlowContractTest`、`DesktopHostFlowContractTest`、`InjectedRoundChannelContractTest`、`GoalLoopEndpointTest`、`LoopTaskAutomationMetaTest`、`CliTaskNoticePresentationTest`）合计 **45 项运行、0 失败/错误、1 跳过**。复跑：`mvn -o -pl soloncode-cli -Dtest=WebHostSinkTaskReportTest,WebHostFlowContractTest,DesktopHostFlowContractTest,InjectedRoundChannelContractTest,GoalLoopEndpointTest,LoopTaskAutomationMetaTest,CliTaskNoticePresentationTest test`。CLI 现在会在后台轮次流中打印最多 12 条结构化任务摘要。Web `TaskNoticeEvent → task.notice` 原映射保留。Desktop `task_notice` 协议携带 TaskNoticeEvent 的结构化 report；前端在后台助手消息头展示最多 12 条任务摘要，余项显示数量提示。摘要作为消息内容展示，不建立可交互状态卡片；soloncode-desktop `npm run build` 通过（TypeScript 检查与 Vite 构建，bundle size 有既有告警）。完整 `npm test` 71 项中 70 通过、1 失败；失败是现有 `packageDesktop.test.ts` 断言包版本 `26.10.15`，而 `package.json` 是 `26.12.5`，与本次 task notice 改动无关，未修改版本清单。真实 Tauri/WebSocket 运行级回放仍未做。

### 6.5 审计后正确性加固（第一批）

- 当前轮 TaskTalent 通知由直接领取改为暂领，正文与报告构造完成、工作记忆写入成功后才结算；写入失败退回。`failedWorkingMemoryAppendDoesNotConsumeTaskResult` 修复前稳定失败（重试后 0 条消息），修复后通过，验证重试仅产生一条正文与一个报告。`SubTaskQueue.collectDone` 先选完整批次再标记，避免计算后续条目失败时留下半批领取。
- Host 在会话受理锁内检查程序请求是否过期并登记 active；过期请求不覆盖新用户轮，开流任务执行前再次检查请求状态。`expiredProgramWhileOpenBlockedCannotReplaceNewUserRun` 使用闩锁阻塞旧程序轮的 `sink.open`，等待其 future 取消，再受理用户轮并释放旧回调；两个轮次都正确取消且均不开流。仍需核对最后一次检查与实际订阅之间的窄窗口，不将本测试等同于所有开流竞态已解决。
- 回归中再次出现 `streamCancelledDuringAdmissionStopsTheRun` 的既有时序失败；原因是 stream 的取消原本要等 submit 返回才补做，执行器可能已先开流。现在受理中的取消随本输入保存，执行器提交前关联轮次句柄并读取取消状态；原用例复跑通过。
- 定向验证：Core 58 项（TaskTalentBackgroundTest、TaskTalentSchedulingTest、ProgramInboxTest、ProgramInboxRaceStressTest）、Goal 7 项、Loop 26 项全通过；Host 51 项（HarnessHostTaskWakeTest、HarnessHostLifecycleTest、HarnessHostContractTest、HarnessStructureGuardTest）全通过；随后两条 Host 竞态用例再次通过。
### 6.6 审计后正确性加固（第二批）

- 程序任务通知：把最后一次领取校验移到延迟正文写入之前；正文成功写入历史后即结算领取，不因写入期间收到停止而退回。写完后再次检查取消，已停止的轮次不进入模型调用。新增 `stopAfterNoticeIsPersistedDoesNotDeliverItsResultAgain`，在会话写入回调内触发停止，验证历史只有一份通知、没有 `ReasonStartEvent`、下一用户轮不重复交付。已有写入失败和开轮前停止用例继续验证退回语义。本实现不承诺对「存储已提交却抛异常」的非原子存储提供事务保证。
- Host 前置拒绝：会话不存在、归属拒绝和输入装饰失败由出票引擎及时结算，不等待巡检、不重派。前两者为 `DROPPED(rejected:...)`，装饰异常为 `FAILED(not_started)`；已失效的旧票据不能改写终态。`HarnessHostProgramAdmissionTest` 的四项回归均关闭巡检，并覆盖队首续发和关闭后的迟到回报。
- 普通 Goal/Loop 的有效性边界仍是受理，不套用任务通知的首次推理校验。尝试把同一校验强加给已受理 Loop 会破坏「在途旧轮结果可记入新版本」和「摘除后在途轮可结算」的既有测试；是否调整这项行为需与在途语义一并决定，不能当作已完成的修复。
- 已同步 Host README 的认领、无头退路说明，以及 `UPDATE_LOG` 相对 v4.2.0 的 Loop 不兼容项。跨模块定向回归：Core 47、Goal 7、Loop 26、Host 37，共 117 项通过。扩大回归另跑 Host 全套 106 项、Core 并发/负载 6 项、Goal 256 项（1 项跳过）、Loop 117 项，均无失败或错误（与定向集有重叠，不叠加计数）。
### 6.7 审计后正确性加固（第三批）

- **停止与执行退出**：已取得独占执行凭据的程序轮响应停止后，运行句柄从可认领集合移到仍计忙的退出集合，直至执行线程实际退出并注销。同一会话的新输入不能在这段时间开轮；等待派发的程序票据仍不挡用户。`stoppedProgramKeepsSessionBusyUntilExecutionExits` 在推理前闩锁中吞掉线程中断，验证旧轮退出前用户输入为 `BUSY`、退出后恢复正常受理。普通请求的登记语义和显式 `PREEMPT_STREAM` 不在本次改动范围。
- **关闭回调隔离**：收件箱关闭时由最多 4 个临时守护线程共享现有会话迭代器，不向巡检池逐会话排队，也不在关闭调用线程执行收件箱回调。`ProgramInboxShutdownIsolationTest` 阻塞其中一个会话的 `onReturned`，验证另外 352 个会话均以 `CANCELLED` 结算；放行后被阻塞的条目也收口。隔离不是强制中止：若所有关闭 worker 都被外部回调阻塞，剩余会话仍须等待回调释放。
- **Host 最终订阅终态**：以本请求的运行句柄成功登记作为程序轮开流依据。订阅初始化期间撤回占位时，Host 只回报一次 `CANCELLED`、`streamOpened=false`，不发本轮推理或串入其他轮次的审批卡；实际开流后挂起审批仍走原有映射。
- **验证**：Core 63 项（2 项跳过）、Goal 7 项、Loop 26 项、Host 108 项，共 204 项，0 失败、0 错误。关闭回归扩到 353 个会话后，另跑 `SessionRunsTest` 与两个关键 Core 回归，共 16 项全通过。两次回归有重叠，不叠加计数。
- 完整 M6 和 M7 仍待 §5 的正式测评和通知回放。Desktop 交互任务卡独立排期，不代替现有通知链路的事件顺序验证。

### 6.8 M7 Web 运行级回放：真实模型与 WebSocket

- 对重新启动的 soloncode Web 实例，用独立浏览器和临时工作区发起测试，不改现有对话或全局模型配置。初次两次模型请求分别返回 HTTP 401、402；后续用请求级 `gpt-6.2-sol` 成功执行。首批错误未进入后台任务链，不计为 ProgramInbox 失败。
- `INBOX_IDLE_03`：真实模型调用 `task_start`，父轮回显任务 ID 后结束，浏览器显示 bash 子任务仍在后台运行。随后发起一次不调工具的探测轮，它也正常结束，且期间未收到该任务报告。之后浏览器在空闲时收到自动通知。故本例覆盖「空闲时开通知轮」，不覆盖「忙时在当前轮合并送达」。未独立记录子代理执行各阶段的服务端耗时。
- 从该测试会话的 WebSocket 记录到恰好一次 `system.user_input`（`source=task_notification`），其后恰好一次 `task.notice`（同一任务 ID，`success`），再收到该通知轮的 `message.delta` 和 `system.done`。既有任务组进入 `is-done`，新通知标记与回答各出现一次；真实模型在回答中准确回显同一 `task_id` 和固定结果 `INBOX_IDLE_RESULT_03`。之后实际调用一次 `task_wait`，没有再次拿到结果。
- `INBOX_BUSY_01`：子任务在父轮结束前报告 `task.done`；父轮的 `bash sleep 45` 结束后、再次推理前，同一个 run 收到一次 `task.notice(success)`，未另开 `system.user_input`。任务组为 `is-done`，父轮回答引用同一任务 ID 和固定结果。
- `INBOX_STOP_01`：收到 `task.start` 后约 1 秒点击 Web 停止，随后收到对应的 `task.done(interrupted)` 和一个 `system.done`。停止后观察至少 45 秒，超过测试要求的子任务等待时间，未收到 `task.notice` 或通知轮输入。
- Goal 三轮回放：以 `/goal --max-iterations 3 --max-duration 2m` 启动，WebSocket 收到三个来源为 `Goal` 的 `system.user_input`，分别对应独立 run，均正常收尾。`/goal` 查询确认 `ITERATION_LIMITED`、`3 / 3`，未观察到第四轮。这验证的是 Goal 迭代上限，不是后台任务自激上限。
- Goal 完成复核：在另一测试会话，首轮的无执行证据完成声明被拒绝，次轮实际 `bash` 成功返回 `INBOX_GOAL_EVIDENCE` 后申报完成；`/goal` 查询确认 `ACHIEVED`、`2 / 3`，并非仅依赖模型自述。
- §5.5 的四个 Web 场景单次实测满足事件与终态断言，§5.6 的真实模型 `task_id` 引用、Goal 完成复核通过。空闲通知回放中，上一轮任务组已切到 `is-done`，但展开按钮的无障碍名称仍显示「后台运行中」；这是待修的 Web 展示问题，不代表结果未结算。真实模型下的后台任务自激上限、原生 Desktop/Tauri 回放仍未验；WebSocket 运行级验证不等同于 Desktop 验收。

### 6.9 测评入口、真实积压与 Web 状态标签

- **Maven 入口**：Core 新增 `-Pstress`（选 `stress`、排除 `perf`）和 `-Pperf`，Goal 新增 `-Pperf`。`perf` profile 只在对应模块测试 JVM 内设 `programInbox.perf=true`，并用 `forkCount=1`、`reuseForks=false`。默认测试不改：原有 stress 仍随默认执行，perf 仍默认跳过。未改根 POM 与公共父 POM。`reuseForks=false` 是测试类级隔离，方法级独立 JVM 需按方法分别执行。
- **真实积压**：`ProgramInboxLoadStressTest#drainsTenQueuedEntriesPerSessionAcrossOneThousandSessions` 令 1,000 个会话各自先被用户轮占住，再各排 10 条（上限 10，第 11 条 `overflow`），全部 10,000 条同时未结算。然后每批 16 个会话释放，校验只派发已释放会话、同会话严格 FIFO 且不重复、程序轮受理后抢先的用户输入被 `BUSY` 拒绝、每条 future 恰好一次结算，最后收件箱无残留。程序轮以 `discard` 结算，不跑模型；它验证的是队列语义，不是新旧吞吐对照。
- **Web 状态标签**（soloncode）：后台任务组状态变化时，统一同步样式、悬停提示、图标和按钮无障碍名称；通知结算的「只改外观」分支和展开/收起都读取组上当前状态。修复位于 `soloncode-cli/src/main/resources/static/js/app-message.js`，新增 `TaskGroupStatusA11yWebContractTest`（2 例，修改前失败、修改后通过）。重启后在运行中的 Web 实例用真实模型复测（`A11Y_IDLE_01`）：空闲通知到达后按钮读作「……已完成，已收起」，再展开、收起均保持「已完成」，悬停提示已清除。
- **验证**：`-Pstress` 下 Core 14 项通过（含上述 1,000 × 10）；`-Pperf` 下 P1 单方法通过；默认 profile 下 Core 69 项（7 项 perf 跳过）、Goal 9 项（2 项跳过）、Host 63 项，均无失败。soloncode 定向 9 项通过。
### 6.10 连续自动唤醒上限：参考与落地

- **deepseek-harness 参考**（`packages/jobs/tool-jobs/src/index.ts`）：后台 job 完成且会话空闲时自动开轮；防自激参数 `maxConsecutiveWakes` 可配但**缺省不设（不限）**，必须 ≥ 1。计数按 Agent 实例存内存，只在用户消息被认领时清零；超限后通知改为注入下一步，不丢弃、不提示、不按时间恢复。它曾缺省为 3，后因「超限后会话无声卡住、客户端看不到有通知在等」改为无缺省。子 agent 完成的唤醒走另一条路径，未见上限。
- **Core**：保持缺省 0（不限，与参考一致），新增运行期 `HarnessEngine#setTaskMaxConsecutiveWakes(Integer)` 与 `TaskTalent#set/getMaxConsecutiveWakes`（受 `assertMutable` 约束）。不限时也计数，运行期改成有限后按已发生次数立即生效。新增 `wakeBudgetCanBeChangedAtRuntimeAndCountsWhileUnlimited`；`TaskTalentBackgroundTest` 21 项通过。
- **soloncode**：按用户决定，在 Web 设置「通用 → 功能开关」的 Subagent 开关下方新增「连续自动唤醒上限」，缺省 3，0 或留空为不限；构建引擎时传入，保存后下发到所有已加载工作区引擎。22 种语言文案、`AgentSettings.copyGeneral` 同步已补。新增 `TaskMaxConsecutiveWakesSettingsTest` 7 例、`AgentSettingsReloadTest` 1 例，均通过；设置相关 110 项中 3 项失败，均与本次字段无关（其中 `GeneralModelDefaultsContractTest.entityDefaultsToZero` 与现有实体缺省值不符）。Desktop 设置面板未加此项。
- **已达上限时的提示（已实现，弥补 deepseek-harness 当年的缺口）**：达到上限不再自动开轮时，由认领该会话的派发器回调 `ProgramDispatcher#held(session, channel, report)`（缺省忽略），`HarnessHost` 在自己的执行器上套 `wrap` 转发给 `HostSink#taskHeld(tenant, sessionId, report)`（缺省只记 info 日志）。只展示、不开轮、不碰流式态；`QUIET`、引擎已关闭、未认领会话、会话已删时不提示。
  - soloncode：Web 新增 `task.held` 事件（载荷同 `task.notice`），前端结算任务组并显示一行「结果将在下次发消息时交给模型」（同一批结果仍在末尾时复用该行，不堆叠），22 种语言已补文案；CLI 打印提示 + 最多 12 条摘要；Desktop 未加界面，走缺省日志（用户明确说不必测桌面）。
  - 回归：Core `spentWakeBudgetNotifiesHeldWithoutOpeningRound`、`quietDeliveryNeverNotifiesHeld`；Host `heldTaskResultsReachSinkThroughHostExecutorOnlyWhenClaimed`（含未认领不提示）；soloncode `WebHostSinkTaskReportTest#heldTaskResultsEmitTaskHeldWithReportAndNoDone`、`CliTaskNoticePresentationTest#heldResultsPrintHintThenReport`、`TaskGroupStatusA11yWebContractTest#taskHeldSettlesGroupsAndShowsSingleHint`（含 22 语言防漏）。
- **运行时复测（重新编译启动后）**：设置项位于「通用 → 功能开关」的 Subagent 开关下方，缺省显示 3。经页面保存按钮依次输入并读回服务端：`0`→0、留空→0、`-1` 与 `abc` 被拒绝（服务端值不变）、`5`→5、`3`→3，测后已恢复为 3。
- **真实模型上限回放**：`gpt-6.2-sol`（HTTP 403）和 `evertro-s2`（链式轮长时间不调工具）未能完成。改用 `claude-opus-5-5`，在全新会话中以 `/model` 固定会话模型，上限为缺省 3，让模型每收到一次完成通知就再启动下一个 `sleep 15` 后台任务（WAKE_1…WAKE_6）：
  - 用户轮启动 WAKE_1；在 29s/51s/72s 各自动开一次通知轮（`system.user_input` 来源 `task_notification`），分别启动 WAKE_2/3/4。
  - WAKE_4 约 93s 完成后，观察到 184s 仍只有 3 次自动通知轮，**第 4 次未自动开轮**；期间 WAKE_4 任务组仍显示「后台运行中」（即上述已知风险）。
  - 发一条用户消息后，WAKE_4 的 `task.notice` 在该用户轮内送达（同一 run，未另开通知轮）；计数清零后 WAKE_5、WAKE_6 各自动唤醒一次，模型到 WAKE_6 按规则停止。
  - 全程 6 个任务各只送达 1 次通知，最终 6 个任务组均为「已完成」。此单次回放与 Core 回归（`wakeBudgetIsNotResetByProgramRound`、`wakeBudgetCanBeChangedAtRuntimeAndCountsWhileUnlimited`）一致。

### 6.11 M6 收尾：P4 / P6 长期 / T1–T4 / T6

**P4 每条排队项的留存（完整 retained，不再是浅层估算）**：400 会话、每会话从 5 条增至 30 条，共增 10,000 条；固定 HotSpot（`-Xms256m -Xmx256m -XX:+UseSerialGC`）、每对快照连取两次直方图（第一次服务全量 GC、清上一轮残留）。活对象直方图 `Total` 差值仍会为负（JVM 内部类收缩），故预算依据取「所有增加类的字节和」这一保守上界：

| 变体 | 5 个样本（B/条） | 中位 | 预算 |
|---|---|---:|---:|
| 共享 renderer、无载荷 | 122.8 / 122.9 / 122.9 / 122.9 / 123.1 | **122.9 B** | 2048 B |
| 每条独立 renderer + 256 字符提示词（接近 goal/loop 的真实形态） | 699.1 / 699.1 / 699.1 / 699.1 / 699.2 | **699.1 B** | 2048 B |

最大增量来自 `[C`（提示词字节，547.9 B/条）与 `Item`/`ProgramRound`/`CompletableFuture`（各 32/32/24 B/条）。结论：P4 达标（≤ 2 KB/条）。整堆 `used` 差值仍作废（受 GC 与堆布局噪声主导），已不引用。

**P6 长期 / 多引擎成本（默认配置下跑 5 分钟）**：4 个引擎 × 50 会话，每 20 ms 投递一条（共 12,563 条），2% 让宿主「收到却不 handle」（走 30 s 超时与巡检退回），混合 REQUEUE/DROP；缺省 2 s 巡检、缺省 30 s 派发超时。

- 稳态 `program-sweep` 固定 4（每引擎 1），`program-sweep-session` 峰值 **12**、多为 9（每引擎 0–3），`program-dispatch` 峰值 11、多为 7，JVM 线程总数 33–38；基线（无引擎）为 0。
- 负载期间所有 `program-*` 线程 CPU 合计 **648 ms / 300 s ≈ 0.216% of one core**（另一轮 5 分钟样本为 0.097%–0.188%）。
- 停止负载后全部 future 收口（`CANCELLED(discarded)` 11,030、`DROPPED(busy)` 1,432、`FAILED(dispatch_timeout)` 233，合计 12,695 = 投递数）；巡检与派发 worker 回收到 0，只剩每引擎 1 个巡检定时线程；引擎 `shutdown()` 后 `program-*` 线程全部退出。

本次测量直接导致两处修复：巡检只把「确实有事可做」的会话交给工作池；工作池改为 `ThreadPoolExecutor(0, 64, 30s, SynchronousQueue)`——有空闲线程就复用、全忙才新建、再满就拒绝本次扫描并下个周期重试（原先 `core = max` 导致每个任务都新建线程）。修复前同一场景：`program-sweep-session` 常驻 **256（每引擎 64 上限）**，JVM 线程 282。

两组对照实测（120 s，同机）：只做「只扫有事的会话」而保留原线程池：峰值 75 个 worker、CPU 0.485%；两项都改：峰值 13 个、CPU 0.269%；最终采用 `SynchronousQueue` 版（300 s）：峰值 12、CPU 0.216%。即线程池那一半不可省，而实现只需要 JDK 现成的 `SynchronousQueue`——先前那版自定义「急切队列 + 未完成计数」在删掉 256 等待队列后已无必要，已移除（少约 60 行自定义并发代码）。

饱和场景（352 会话、64 worker 全被阻塞）下 5 次测量最后会话进入收尾回调相对饱和点的延迟为 **17、17、13、16、14 ms**，与有等待队列时（9–36 ms）相当；`ProgramInboxSweepThreadTest` 全绿。

**T1–T4 新旧对照**：同一份 `TaskWakeComparisonTest` 分别在迁移前 `445e0c906`（`TaskWakeHandler` + `HarnessHost.wakeForTasks`）与当前源码上运行，新旧各有独立 JVM；只用两边共有的公开 API，新路径独有配置用反射设置。

| 场景 | 旧路径 | 新路径 |
|---|---|---|
| T1 空闲时 1 个任务结束 | 1 用户轮 + 1 通知轮、4 次模型请求 | 相同 |
| T2 会话忙时 3 个任务结束、本轮内 `task_wait` 取走 | 1 轮、6 次请求（未多开通知轮） | 相同 |
| T3 通知轮再启动任务（自激） | **31 次通知轮 / 94 次请求，无限继续** | **3 次通知轮 / 12 次请求，到上限即停** |
| T4 宿主 `wrap` 每次耗时 2 s | 子任务线程阻塞在 `HarnessHost.wakeForTasks` **1998 ms** | 阻塞 **0 ms**（只入队） |
| T4 任务完成与用户受理重叠（`admitted` 耗时 3 s） | 两边均 2 轮、无额外通知轮 | 相同 |

T1/T2/T4admit 行为一致，T3、T4wrap 是新架构的直接收益。T3 的旧路径因无上限而自然终止于 30 次的观测上限，不是架构自行停止。

**T6 宿主接入代码量**（`git` 统计，`soloncode` HEAD `4adbf5a5` 对比工作区）：

| | 旧 | 新 |
|---|---|---|
| `HarnessHost` 里的注册/特殊路径 | `addExecutor` ×2、`addWakeHandler` ×1、`wakeForTasks`/`runProgram` ×2 | `addProgramDispatcher` ×1，无专属路径 |
| `HarnessHost` 行数 | 1454 | 1433 |
| soloncode 中的旧接口引用（主源码） | 3 个文件 5 处（`addExecutor`/`defaultExecutor`/`TaskWakeHandler` 等） | **0** |
| 按来源通道写的特判（`SOURCE_TASK_NOTICE`/`task_notification`） | 4 个文件 7 处 | 3 个文件 7 处（Web/Desktop 已不再需要） |

核心接口净减少两套注册（goal、loop 执行器）与一套唤醒回调；宿主侧净增 `HostSink#taskHeld` 一个缺省回调。

**复跑命令**：

```bash
mvn -o -pl solon-ai-harness-core -Dtest=ProgramInboxMemoryPerfTest#p4RetainedPerQueuedEntry \
  -DprogramInbox.perf=true -DforkCount=1 -DreuseForks=false \
  '-DargLine=-Xms256m -Xmx256m -XX:+UseSerialGC -XX:-DisableExplicitGC' test
mvn -o -pl solon-ai-harness-core -Dtest=ProgramInboxLongRunPerfTest \
  -DprogramInbox.perf=true -DprogramInbox.longRunSeconds=300 -DforkCount=1 -DreuseForks=false test
mvn -o -pl solon-ai-harness-host -Dtest=TaskWakeComparisonTest \
  -DprogramInbox.perf=true -DforkCount=1 -DreuseForks=false test
# 对照：在 target/program-inbox-baseline（git archive 445e0c906 + 同一测试文件）里跑同一条命令
```

### 6.12 宿主接入简化：来源常量与 @子代理 归属

从 soloncode 使用角度复核后，否定了 `ProgramSource` enum / 值对象（来源是开放集合；enum 会把插件身份写进 core、违反 `inbox → input` 的包边界；值对象里的展示名属宿主文案、`agentMention` 与 `HarnessInput.agentAware` 重复），改用仓库既有的字符串常量写法：

| 改动 | 位置 | 说明 |
|---|---|---|
| 新增 `GoalExtension.SOURCE_GOAL`、`LoopExtension.SOURCE_LOOP` | goal / loop 模块 | 与 `TaskTalent.SOURCE_TASK_NOTICE` 同形；`GoalRuntime` / `LoopScheduler` 内的裸 `"goal"` / `"loop"` 已替换 |
| loop 程序输入 `agentAware(true)` | `LoopScheduler.execute` | 提示词是用户原文；此前只有 Web 在 `Builder.input` 里补设，桌面端 / CLI 不解析。现在由产出方决定，各入口一致 |
| goal 保持不解析 | `GoalRuntime.execute` | 核实发现：完整模式提示词以 `\n\n` + 引导语开头，精简/极简模式才以目标原文开头（`GoalPromptBuilder`）。开启解析会只在预算吃紧时生效，并把提及从目标里剥掉。Web 以前对 goal 开着，属于这种不一致，已一并收尾 |
| 删除 Web 的来源改写 | soloncode `WebGate` | 此前把 `goal` 改写成 `Goal` 再入引擎，导致 Web 的 `getProgramChannel()` 与其它入口不同。展示名改由 `WebEvent.toSourceLabel` 一处转换（`goal→Goal`、`loop→Loop`，已是展示名的旧历史直通），实时事件与历史接口均为 source 原始通道、sourceLabel 展示名 |
| soloncode 裸字符串 | `DesktopRunSink`、`DesktopHostSink`、`WebRunSink` | 改为模块常量；`WebRunSink.programLabel` 委托 `WebEvent.toSourceLabel` |
| 结构守卫 | `InjectedRoundChannelContractTest#programChannelsAreComparedByConstantsAndNotRewritten` | 读 `getProgramChannel()` / `getOrigin().getChannel()` 的行不得含 `"goal"` / `"loop"` / `"task_notification"` / `"Goal"` / `"Loop"` 字面量，入口不得 `in.origin(...programLabel(...))`；变异验证：把 `DesktopRunSink` 改回裸字符串时该测试失败 |

**验证**：goal 260 项（2 跳过）、loop 118 项、host 114 项（5 跳过）全套无失败；新增 `GoalInboxRoundTest#programInputUsesSourceConstantAndDoesNotParseAgentMention`、`LoopLocaleTest#programInputUsesSourceConstantAndAllowsAgentMention`、`WebEventUserInputTest#programChannelsMapToLegacyLabelsForNewAndOldHistory`。soloncode 定向（结构守卫、Web/桌面宿主契约、来源标签）无失败；`AgentSettingsControllerTest#builtinStillReadableAfterOverrideFileExists` 失败属既有（子代理定义覆盖，与本改动无关）。

**未做**：`BufferedCommandOutputFactory` 预设、`HostSinkAdapter`——仅 2 处使用 / default 方法已使不实现零成本，收益不足。

| 阶段 | 交付内容 | 必须通过的测试 | 完成标准 | 估时 |
|---|---|---|---|---|
| M0 | 回答第 7 节问题；测出 P5 旧路径基线；pom 加 test-jar 和 tag 分组；核对第 7 节「实现时确认」各项 | 现有全量 `mvn test` | 决策与核对结果记录进本文档 | 0.5 天 |
| M1 core | `inbox` 包、`submitProgram` / `addProgramDispatcher`、票据与二次校验、巡检、`ProgramRoundInterceptor`、InputPipeline / AdmittedRequest / SessionControl / HarnessEngine 改动、4.1 的测试工具与钩子 | A1-A31、F1；P2-P6；S1、S5 | `mvn -pl solon-ai-harness-core test` 全绿；S1 跑 2,000 次赛跑无失败 | 4-5 天 |
| M2 task | TaskTalent 改为无条件投递、三个配置项、轮次开始时推 `TaskNoticeEvent`、退回逻辑；删除唤醒处理器 | B1-B16、F2；P1、P7-P10；S2、S6 | `TaskTalentBackgroundTest` 全绿 | 2.5 天 |
| M3 host | 注册单个派发器、开轮时带上通道、删除旧代码 | C1-C7；现有 `HarnessHostContractTest` 全绿 | `mvn -pl solon-ai-harness-host -am test` 全绿 | 1.5 天 |
| M4 goal | `execute` 只走收件箱、`GoalOutcomes`、二次校验、后台任务在跑时跳过；删除 GoalExecutor 及注册/claim/fallback 分支 | D1-D11；P11-P13；现有 goal 测试改写后全绿；S3 | `mvn -pl solon-ai-harness-goal -am test` 全绿 | 1.5 天 |
| M5 loop | 只走收件箱；找不到会话 / 会话忙都 skip；删除 LoopExecutor 及注册/claim/fallback 分支 | E1-E4；现有 loop 测试改写后全绿 | `mvn -pl solon-ai-harness-loop -am test` 全绿 | 1 天 |
| M6 测评 | S4、P1-P6（性能）、T1-T6，在参考机上定预算 | `-Pstress`、`-Pperf` | 5.1 全部为 0；性能预算写成常量；对照结果入档 | 2 天 |
| M7 下游和文档 | soloncode 3 个 sink 和 2 个契约测试、5.5 的回放；harness-core / host / goal / loop 的 README；UPDATE_LOG 对照表 | F3、F4、5.5 | 根目录 `mvn test` 全绿；soloncode 测试全绿；文档里的接口名都能在源码里找到 | 1.5 天 |

合计约 15-16 个工作日（比 v3 多约 2 天，主要是票据、退回、巡检和移植用例）。M1 是关键路径；M2-M5 都只依赖 M1，可以并行。

注：5.3 的性能指标也编号为 P1-P6，与 4.4 的移植用例 P1-P14 不同；里程碑表中 M6 的「P1-P6」指性能指标。

---

## 7. 实现时确认项

五项产品决策已在 0.1 节确认。下列源码实现细节已在 M1-M5 实施时核实并记录；除非回归发现新事实，不再需要额外产品拍板。

| # | 实现细节 | 影响到哪里 | 处理原则 |
|---|---|---|---|
| 1 | trace 和错误如何绑定本轮请求 | 3.3 (4) | 通过 request-level `ReActRequest` 观察器结算，不回读 session 当前 trace；已落地 |
| 2 | Host 是否能识别原始输入并获取取消终态 | 3.4 / R8 | `HostInput.isProgram()` 标识程序轮；`ProgramRequestState` 提供请求级取消信号；已落地 |
| 3 | 派发占位超时、删除和关闭如何回调 | 3.7 / R7 | ProgramInbox 为 RENDERING、OFFERED、CLAIMED、READY 做超时/取消收口；已落地并覆盖回归 |
| 4 | 删除会话后的状态判定 | 3.3 (1)、R15 | ProgramInbox 有 session id tombstone；迟到租约会 release；已落地 |
| 5 | 会话级后台任务状态来源 | 2、R13 | `TaskTalent` 提供会话级运行任务查询；已落地 |
| 6 | TaskNoticeEvent 与程序输入消息的时序 | 3.3 (4)、A31 | 先写入延迟正文，再在 request observer 结算并推事件；写入失败回退；已落地并测 |
| 7 | GoalOutcome / LoopOutcome 的公开性 | 3.6、3.9 | LoopOutcome 包内化；GoalOutcome 保持 public 供目前仍存在的外部静态证据工具调用；未删结果类型本身 |

## 8. 主要风险

| 风险 | 怎么发现 | 怎么缓解 |
|---|---|---|
| 唤醒丢失（触发点漏了某条路径） | S1、S2、S5、A28、A29、B13 | 所有触发点统一调幂等的 `pump`；`handle` 非 TASK 出口也 pump；巡检兜底（最坏延迟 = 巡检间隔） |
| 同一条目跑两次 | A23、A24、S5 | 派发票据，作废票据的 `handle` 当场 `IGNORED`（I7） |
| 已领取的任务结果丢失 | A25、B8、B14、S2、S6 | 首次推理开始才结算，之前结束一律 `onReturned`（I6）；5.1 结果对账 |
| 用户输入被程序条目挡住 | A10、S6、P4 | 受理判定不看程序收件箱（R1）；5.1「用户输入被延后」为 0 |
| 过期的 goal/loop 轮被执行 | D4、E4、P11、P13 | 派发时渲染 + 受理后二次校验（R16）；残余窗口由 goal `commit` 锁兜底 |
| goal 的同步等待挂死 | D9、S4 | DROP 不排队（R11），只等已派出的一轮；条目一定会完成（3.7）；调度器停止时中断等待并取消 future |
| 自激循环把 Token 烧光 | B11、T3 | 连续唤醒上限（只在用户输入受理时清零）；宿主缺省建议设为 3；goal 在后台任务在跑时跳过（R13） |
| 宿主派发器写错把会话卡住 | A9、S5 | 派发超时退回队首 + 票据作废；WARN 日志 |
| 无头线程失控 | S3、P6（性能） | 并发由 goal/loop 调度器约束；安全上限 64 |
| 巡检开销 | P3（性能） | 只扫非空会话；空闲引擎为零开销；间隔可配 |
| 删除 4.2.0 已发布的 Executor API | UPDATE_LOG 对照表、下游编译 | 已确认 DEC-2：不保留双路径；在 v4.3.0 对照表明确标「删除、不兼容」，仓库和 soloncode 同窗口改完 |
| soloncode 跟改滞后 | F3、F4、5.5 | M7 和 M3 合在同一个版本窗口里发 |

---

## 9. 是否值得做：收益、成本与必要性判断

### 9.1 相对当前代码的实际收益

当前代码不是不能工作，`HarnessHost` 也已经把三套接线集中在一个方法里；ProgramInbox 的价值不是「立刻少很多代码」，而是把三种后台轮次从三个对外协议收回到一个核心模型。

| 当前代码的事实 | ProgramInbox 后的收益 |
|---|---|
| `HarnessHost.bindProgramRuns` 要分别注册 goal、loop、task 三条入口（HarnessHost.java:1038-1055） | 宿主只注册一个派发器；HarnessHost 用户完全看不到注册动作 |
| GoalExecutor 返回 `GoalOutcome`，LoopExecutor 返回 `LoopOutcome`，TaskWakeHandler 返回「是否受理」boolean，三种返回约定不同 | 生产方统一提交 `ProgramRound`，统一等 `RoundResult`；各模块只在内部把结果映射成自己的调度结局 |
| goal / loop 复用 `runProgram`，task 另走 `wakeForTasks`；task 还要切到 boundedElastic、等受理最多 30 秒（HarnessHost.java:1062-1100） | 都走 `handle` + `InputOutcome`；任务 worker 不再同步等宿主受理 |
| 任务报告有两种形态：本轮推理前送达用 `TaskNoticeEvent`，唤醒新轮用 `ATTR_TASK_REPORT` | 两条路径都在首次推理前发 `TaskNoticeEvent`；删除宿主属性和 UI 特判 |
| task 能否跨轮存活隐式取决于有没有注册 wake handler | 变成显式、稳定的 `taskCrossRound=true`（DEC-3） |
| 忙、HITL、主体、作用域、归属的检查由不同入口分担 | 所有真正开轮的动作最终都经过 `handle` 的同一套预检和受理 |
| 再增加一种后台触发源，就要再设计一套 Executor / WakeHandler 和返回值 | 新生产方只提交 `ProgramRound`，不再扩大宿主 API |

长期收益主要是：**API 口径统一、生命周期显式、竞态可以在核心集中证明、以后不继续复制第四套/第五套回调。**

### 9.2 成本与不能夸大的地方

| 成本 / 限制 | 说明 |
|---|---|
| 核心复杂度上升 | 新增收件箱状态机、票据、二次校验、退回语义、future、巡检、无头执行器、队列上限；复杂度只是从宿主/API 边界收回核心，不会消失 |
| 实现和验证成本高 | 方案列出 A1-A31、B1-B16、C1-C7、D1-D11、E1-E4、P1-P14 以及压力/性能测试；预计 15-16 个工作日 |
| 公开 API 不兼容 | DEC-2 会删除 4.2.0 已发布的 GoalExecutor / LoopExecutor 体系；必须明确记入 v4.3.0 变更对照表 |
| 仍不是字面上的「只有 handle」 | 自己写宿主时仍要注册一个 `addProgramDispatcher`，再把收到的输入送进 `handle`；这是请求级输出模型的结构性限制 |
| 出现新的核心故障面 | 票据过期、巡检漏扫、future 不收口、无头线程上限、关闭竞态都需要新测试守住 |

### 9.3 小改方案为什么不够

| 小改方案 | 能解决 | 留下的问题 |
|---|---|---|
| 只删除 TaskWakeHandler，任务结果永远等下一次用户输入 | 最简单，真正只剩用户调用 `handle` | 失去「任务完成后自动继续推理」；后台任务用户体验退化 |
| 只把 TaskWakeHandler 内化到 HarnessHost | 使用 HarnessHost 的人看不到 task 回调 | core 仍暴露 wake handler；goal/loop/task 仍是三种协议；自己写宿主仍要接线 |
| 只统一 GoalExecutor / LoopExecutor | 减少一个接口 | task 仍是独立路径，双形态任务报告和 30 秒等待都不变 |
| 只做一个通用 dispatcher，不做收件箱/票据/退回 | 表面 API 统一，改动小 | 宿主异步执行器一旦延迟/拒绝就会丢或重复；用户抢先、HITL、关闭竞态没有统一收口 |
| 直接改成 deepseek 的会话级事件流 | 真正消除「引擎 → 宿主 → 引擎」 | 会推翻 4.2 的 `handle → InputOutcome → request.stream` 契约，是更大的版本级重构 |

### 9.4 必要性结论与执行建议

- **功能上不是必须**：当前实现能够运行；如果接受后台任务只在下一次用户输入时送达，甚至可以直接删除自动唤醒，不需要 ProgramInbox。
- **架构上有必要，但前提是两个需求都成立**：① 后台任务完成后必须能自动开轮；② goal、loop、task 都要遵守「统一 `handle` 入口 + 统一 `InputOutcome` 处理」。这两个要求同时存在时，某种收件箱 / 驱动层是绕不过去的。
- **本方案是 4.2 请求级输出模型下的折中，不是终局**：它把三套业务回调统一成一个基础设施派发器，但没有彻底消除回调。真正的终局是会话级输出订阅，留到后续大版本讨论。
- **建议继续做，但分两个提交阶段，不保留兼容双路径**：
  1. 第一阶段完成 M1-M3（core + task + host），先证明票据、退回、用户优先、任务通知和 HarnessHost 路径正确；这里已经解决当前最不合理的 TaskWakeHandler。
  2. 通过正确性门槛和压力测试后，再完成 M4-M5，删除 GoalExecutor / LoopExecutor 并迁移 goal/loop。
  3. 任一阶段若 5.1 的门槛过不了，不继续扩大迁移范围。

因此，决定做它的理由不应该写成「代码更少」，而应写成：**用一次核心复杂度投资，换掉持续扩散的宿主协议和不可证明的跨轮竞态。** 如果不准备长期维护 goal / loop / task 这三类自动轮次，或者不需要任务自动唤醒，则不值得做完整版。

## 附录 A：前两版被否定的做法及原因

| 做法 | 否定原因（核对依据） |
|---|---|
| 程序输入复用用户积压（QueueStore） | 续发还原用 `HarnessInput.of` 而非 `ofProgram`，丢失程序标记，`/xxx`、`@代理` 会被当命令执行（QueueItem.java:100-136）；文本上限 4096、队列上限 20 条，装不下 24K 的任务通知（QueueStore.java:46-48、TaskTalent.java:303）；`/queue` 会展示程序输入，停止时 `cancelPending` 一并清空（QueueStore.java:275-283） |
| 派发条件只看「没有运行流」 | 派发线程上的输入豁免待审批拦截（SessionControl.java:240），会在待审批时开出一轮；派发条件必须用 `isOccupied`（SessionStatus.java:157） |
| 派发只挂在 `afterRun` | 审批只写决策、不续流时没有新运行，收件箱会卡住；需在 HITL 分支补 pump |
| 公开 `onTurnEnd` 扩展钩子 | 异常退出时拦截器结束回调会被跳过（AdmittedRequest.java:58-59）；漏了「审批挂起」这一结局；改为按条目完成 future，结局含 SUSPENDED、DROPPED |
| goal 改成「空闲就投一条」、忙时排队 | goal 调度器管着全局节拍、每扩展最多 4 轮并发、5 秒间隔、归属检查和重启恢复（GoalScheduler.java:37-65、306-347），拆掉会放开并发、成本失控 |
| 引擎上只有一个无认领条件的派发器 | soloncode 的 CLI、Web、桌面各传自己的过滤条件（CliShell.java:121、WebGate.java:118、WsGate.java:121），无头模式和 ACP 传 `programRuns(false)`（PrintMode.java:167、AcpLink.java:146），必须支持认领条件与无人认领时的策略 |
| 续发直接走 `route → startRun` | 开轮时通道传 null（HarnessHost.java:799），`isProgram()` 会变成 false；需按输入补上通道 |
| （v3）`HOLD`：没人认领时留在队列里 | 队首阻塞同会话后续条目（R4）；改为投递当场 `SKIP` |
| （v3）合并键也匹配运行中的条目 | 通知轮期间完成的任务被并进正在跑的那条，结果滞留（R2） |
| （v3）任务完成时按会话忙闲决定是否投递 | 与 `afterRun` 的 `endRound` 赛跑会两边都不投（R3） |
| （v3）派发超时直接退回队首 | 宿主执行器里的旧输入稍后仍会 `handle`，同一条目跑两次（R5）；需要票据 |
| （v3）领取即结算 | 受理后、首次推理前失败或被停，结果丢失（R6）；改为首次推理才结算 |
| （v3）宿主在续发结束时调 `engine.pumpProgram` | 回到宿主调引擎特殊方法；且积压插件收口晚于 `handle` 返回时会漏触发（R7）；改为 `handle` 出口 pump + 巡检 |
| （v3）`pump` 在会话锁内查归属 | 租约实现可能有网络 IO（R8）；改由 `handle` 的 `NOT_OWNER` 保证 |
| （v3）无头固定 2 线程 + 有界队列 | goal 轮长达数分钟时排队超时、反复重派（R10） |
| （v3）放弃判定写在 `release()` 里 | `afterRun` 每次都会调 `release()`，正常结束被误判（R12） |
| （v3）票据检查放在预检之后 | 预检拒绝的条目卡在派发中等超时、再无限重派；改为票据检查放在最前 |
| 受理之后再渲染（照搬 deepseek 的 claim at pre-step） | `HarnessInput.text` 是 final（HarnessInput.java:77），宿主在 `handle` 之后用自己持有的输入对象取文本（HarnessHost.java:615），受理后无法替换文本；改为派发前渲染 + 票据 + 退回 + 受理后二次校验 |

## 附录 B：测评结果

### 本机性能取样（P1–P3、P5 新路径）

环境：Intel Core i7-1068NG7 @ 2.30 GHz，JVM 可见 8 个逻辑 CPU，macOS 26.7.1 x86_64，Oracle HotSpot JDK 8u181。每个场景独立 JVM，关闭巡检，预热 3 轮后取 5 组。下表的 P50 和 P99 分别是各组对应分位数的中位数；只作本机记录，不作为 CI 性能阈值。

| 指标 | 每组操作数 | P50 | P99 | 口径 |
|---|---:|---:|---:|---|
| P1 空闲派发 | 1,000 | 6.97 µs | 24.73 µs | `submitProgram` 到派发器入口，不含宿主执行 |
| P2 核心收尾派发 | 1,000 | 11.30 µs | 40.88 µs | 从调用真实 `AdmittedRequest.afterRun()` 到派发器入口，不含模型调用、运行流注销或宿主收尾 |
| P3 空收件箱 `pump` | 100,000 | 32 ns | 33 ns | 含 `System.nanoTime()` 计时开销，不代表有负载时的 `pump` |
| P5 并发闭环吞吐（当前路径） | 8 × 1,000 / 轮，5 轮 | **96,562.7 op/s 中位数** | 不采 P99 | 8 producer + 8 dispatcher/handle，包含 submit、派发、handle、discard 和 future 终态；预热 3 轮，计时从 16 个 worker 均 ready 后开始；本地无网络、巡检关闭；旧路径基线缺失 |

复跑命令（从项目根目录使用当前版本的本地依赖构件）：

```bash
mvn -o -pl solon-ai-harness-core -Dtest=ProgramInboxLoadStressTest,ProgramInboxRaceStressTest,ProgramInboxSweepThreadTest,ProgramInboxTest test
mvn -o -pl solon-ai-harness-core -Dtest=TaskTalentBackgroundTest#s6CoalescesCrossRoundTaskResultsAndUserDrainsRemainder test
mvn -o -pl solon-ai-harness-goal -Dtest=GoalSchedulerTickTest,GoalInboxRoundTest test
mvn -o -pl solon-ai-harness-host test
for scenario in p1IdleDispatch p2AfterRunDispatch p3EmptyPump; do
  mvn -o -pl solon-ai-harness-core "-Dtest=ProgramInboxPerfTest#$scenario" \
    -DprogramInbox.perf=true -DforkCount=1 -DreuseForks=false test || break
done
mvn -o -pl solon-ai-harness-core "-Dtest=ProgramInboxPerfTest#p5ConcurrentThroughput" \
  -DprogramInbox.perf=true -DforkCount=1 -DreuseForks=false test
```

### P4 排队对象与 P6 双引擎回收

- **P4**：复跑固定 HotSpot 配置：400 个会话持有受理占位，每会话从 5 条增至 30 条，共增 10,000 条。5 组 HotSpot 活对象直方图均核对到 `Item`、`ProgramRound`、`CompletableFuture` 各新增 10,000 个，合计浅层对象 **880,000 B，即 88 B/条**。本次整堆 delta 为 −3,085,376、+221,624、−3,085,336、+221,624、−3,387,560 B，中位数 −3,085,336 B，显示该差值被 GC/堆布局噪声主导，不能作 retained size。88 B 不含队列扩容、独立 renderer、输入文本及引用对象，P4完整 retained size 仍未测得。
- **P6 双引擎回收**：同时启动两个独立引擎，每个引擎投递 4 个阻塞的超时收尾回调。每池观察到 4 个活跃回调、64 个已创建 worker，两池共 **128 个 worker**（不含定时、派发和任务线程）；说明受控高频负载下池可达到上限。放行后 8 个 future 均以 `dispatch_timeout` 收口；约 **30.01 秒**后两个池在引擎仍运行时都归零，随后关闭引擎，两个定时执行器与工作池均终止。测试巡检频率为 5 ms，不代表默认配置线程常态。
- **P6 默认巡检**：每引擎 4 个会话，使用默认 **2,000 ms** 扫描周期，dispatch timeout 设 2,200 ms；两个引擎的回调闸门都捕获到 8 次回调进入（4 会话各有重试），采样瞬间每池 **4 个 active / 8 个 worker**。说明默认频率下也可能因超时重试回调扩张到会话数两倍；仍受 64 线程上限约束。等待和采样间存在时间竞态，此为所观察的一次样本，不是常态比例。
- **P6 饱和队列重试延迟**：将 352 个未回应派发项压入同一引擎（10 ms 测试巡检周期），阻塞 64 个 worker 的回调，确认 256 项扫描队列满。累计 10 次重复测量，最后一个会话首次进入收尾回调相对观测到饱和的时间：**9、13、20、12、13、16、20、23、36、11 ms**，中位数 **14.5 ms**，范围 9–36 ms；352 个 future 每轮最终均为 `dispatch_timeout`，线程不超过 64。延迟从饱和快照计时，不含真实模型/网络；测试巡检周期是 10 ms，不代表默认 2 秒生产配置。

```bash
mvn -o -pl solon-ai-harness-core -Dtest=ProgramInboxMemoryPerfTest \
  -DprogramInbox.perf=true -DforkCount=1 -DreuseForks=false \
  '-DargLine=-Xms256m -Xmx256m -XX:+UseSerialGC -XX:-DisableExplicitGC' test
mvn -o -pl solon-ai-harness-core -Dtest=ProgramInboxSweepThreadTest test
mvn -o -pl solon-ai-harness-core '-Dtest=ProgramInboxSweepThreadTest#p6DefaultSweepCadenceDoesNotCreateWorkersPerRepeatedScan' \
  -DprogramInbox.perf=true -DforkCount=1 -DreuseForks=false test
mvn -o -pl solon-ai-harness-core '-Dtest=ProgramInboxSweepThreadTest#p6ReclaimsSweepWorkersAfterOverlappingEngineLoad' \
  -DprogramInbox.perf=true -DforkCount=1 -DreuseForks=false test
```

### T5：迁移前后 Goal 顺序路径诊断

旧基线用迁移前提交 `445e0c9065537f35286ae8f596f77bacd681b2f1`，不是 `v4.2.0` 标签。新旧使用同一 `GoalProgramComparisonTest`、本地 HTTP 模型替身与 `GoalRuntime.runRound` 缺省路径，不注入宿主或自定义 executor。顺序样本曾在冷态测得 1.151×，每路径预热后交错跑三个独立 JVM，又测得中位数 2,017 ms vs 2,080 ms（1.031×）。冷暖差异说明JIT/运行态会显著影响结果；T5只作顺序路径诊断，正式并发比较见下一节 P5。

```bash
# 从项目根目录运行；旧基线使用新建、空的归档目录。
fixture=solon-ai-harness-goal/src/test/java/org/noear/solon/ai/harness/extension/goal/GoalProgramComparisonTest.java
baseline=target/program-inbox-baseline-replay
mkdir -p target
compare_goal() {
  mvn -o -pl solon-ai-harness-goal -am -Dtest=GoalProgramComparisonTest \
    -Dsurefire.failIfNoSpecifiedTests=false -DprogramInbox.perf=true -DforkCount=1 -DreuseForks=false test
}
mkdir "$baseline" &&
  (git archive 445e0c9065537f35286ae8f596f77bacd681b2f1 | tar -x -C "$baseline") &&
  cp "$fixture" "$baseline/$fixture" &&
  compare_goal && (cd "$baseline" && compare_goal)
```

### P5：迁移前后 Goal 并发无头基准

旧版来源为迁移前提交 `445e0c9065537f35286ae8f596f77bacd681b2f1`。同一 `GoalProgramComparisonTest#concurrentHeadlessGoalThroughput` 在新旧代码各自全新独立 JVM 执行，固定 16 个驱动线程、每批 1,000 会话、每会话串行完成 10 轮，loopback HTTP 模型用独立线程池服务。每条路径先做 3 批 × 32 会话 × 10 轮预热，再测 5 批 × 1,000 会话 × 10 轮。每批都校验 10,000 次模型请求、170,000 Token、每会话 10 次迭代；未完成轮次会令样本失败，不以提交数冒充吞吐。驱动并发放在会话之间，避免旧版会话忙时跳过；这测的是生产性真实轮次吞吐，不是每会话同时排 10 条程序输入的队列语义测试。五批计时中位数按新旧交错运行，每个表格样本均为独立 JVM；五个样本所需的 10 次测试均通过。

五个独立 JVM 样本按新旧交错运行（旧版先归档为独立源码树并使用同一测试夹具）：

| | 五批中位耗时（ms） | 五样本中位数 |
|---|---|---:|
| 迁移前 | 16,969 / 15,107 / 19,125 / 13,805 / 19,131 | **16,969 ms** |
| ProgramInbox | 12,106 / 12,184 / 15,137 / 13,894 / 16,322 | **13,894 ms** |

中位数比值 **0.819×**（约快 18.1%）。所有样本均完成 10,000 请求和 170,000 Token；测得模型 HTTP handler 峰值并发为 5–9，确认并非串行替身。此结论只适用于固定并发 16、每会话串行 10 轮的 Goal headless 负载；不是所有应用或任务输入队列的普遍性能保证。复跑命令（迁移前 `git archive` 目录已包含同版本夹具）：

```bash
for i in 1 2 3 4 5; do
  mvn -o -pl solon-ai-harness-goal -am '-Dtest=GoalProgramComparisonTest#concurrentHeadlessGoalThroughput' \
    -Dsurefire.failIfNoSpecifiedTests=false -DprogramInbox.perf=true -DforkCount=1 -DreuseForks=false test
  # 交替在迁移前归档目录运行同一命令，以降低机器负载漂移影响
  (cd target/program-inbox-baseline && mvn -o -pl solon-ai-harness-goal -am \
    '-Dtest=GoalProgramComparisonTest#concurrentHeadlessGoalThroughput' \
    -Dsurefire.failIfNoSpecifiedTests=false -DprogramInbox.perf=true -DforkCount=1 -DreuseForks=false test)
done
```

### 尚未验收

**已完成（见 §6.10、§6.11）**：P4 完整 retained size（活对象直方图，123 B / 699 B 每条）；每会话 10 条待处理条目的队列压测（1,000 会话 × 10 条）；P6 默认频率的长期/多引擎成本（4 引擎 5 分钟）；T1–T4、T6 新旧同条件对照；真实模型的后台任务自激上限（claude-opus-5-5）。Web 四个运行级场景与真实模型完成复核见 §6.8。

**仍未完成**：

1. **原生 Desktop/Tauri 回放**；Desktop 交互式状态卡独立排期。用户已明确当前不必测桌面。
2. **§3.8 可观测两项未实现**：`program.pending` / `program.active` 会话状态和 `ProgramInboxStats` 计数。实际落地只做了 `[Harness][program]` 日志（7 处），测评靠测试类自己的探针与直方图，监控需求未有使用方提出。建议：等真有宿主要做「后台排队中」展示或线上监控时再加，否则是为假设需求付接口成本。
3. **§4.1 的两条设计选择已偏离**：测试工具没有集中到 `features/ai/harness/inbox/` 并用 test-jar 共享（各模块自备 fixture，`HarnessFixtures` 在 core 测试内）；`InboxProbe` / `RecordingDispatcher` / 统一事件日志 `checkInvariants` 未按原文构建，而是用各测试类内的针对性断言覆盖了同样的不变量（无重叠、用户优先、审批期不派发、无漏派/重派/悬挂）——**效果等价，但不如原设计那样一次检查全部场景**。
4. **S1–S6 压测未按原文规模跑**：已覆盖的是 S2 子集（8 会话 × 12 轮有界确定性负载）、S4（负载中关引擎）、S5（拒绝与超时重试）、`S6` 语义（用户与程序争抢、1000×10 积压）、2,000 轮投递/受理赛跑（`ProgramInboxRaceStressTest`）；**没有**的是 2,000 会话 S1、100×50 任务 + 随机停止/`/clear` 的完整 S2、S3 的 200 会话 goal 并发、S5 的 10%/5%/5% 三路故障注入配比。这些都是「更大更强」的压测，不影响已有结论，但原文承诺的规模未到。
5. **§5.6 的 `ProgramInboxLlmIT`** 未建：真实模型冒烟以 §6.8 / §6.10 的一次性手工回放代替，没有变成可重跑的 IT 类。
6. **§5.3 的 P1–P3、P5 只有新路径取样**（附录 B），P5 的新旧对照只对 Goal 并发 headless 路径做过；P2 收尾延迟、P3 空调用开销的预算尚未在参考机上定死成常量。

## 附录 C：修订记录

| 版本 | 日期 | 变化 |
|---|---|---|
| v1 | 2026-12-05 | 统一收件箱：把 QueueStore 搬进核心，goal/loop 改投递驱动、`onTurnEnd` 钩子 |
| v2 | 2026-12-05 | 核对源码后改为内存级程序收件箱、goal/loop 调度器保留、带认领条件的派发器（v1 被否定的原因见附录 A） |
| v3 | 2026-12-05 | 补齐示例代码、完成点矩阵、测试矩阵、测评与里程碑 |
| v4 | 2026-12-05 | 对照 deepseek-harness 逐条核对 v3，修正 R1-R16：用户优先、合并只看排队中、无条件投递、`SKIP` 取代 `HOLD`、派发票据、首次推理才结算、`handle` 出口 pump + 巡检、`pump` 不查归属、核心补主体、无头并发由生产方约束、DROP 不排队、`discard()` 独立、goal 在后台任务在跑时跳过、排队上限、关闭期间不投递、受理后二次校验；新增 A23-A31、B12-B16、D10-D11、4.4 移植用例 P1-P14、S6 与三项正确性门槛；第 7 节重排 |
| v4（决策确认） | 2026-12-05 | 确认 DEC-1～DEC-5：loop 无会话跳过、直接删除 GoalExecutor / LoopExecutor 体系、taskCrossRound 缺省 true、用户优先、loop 忙时跳过；移除兼容双路径和对应测试；新增第 9 节收益 / 成本 / 必要性反思，明确本方案只把三套业务回调收敛为一个基础设施派发器，不是字面上的「只有 handle」终局；落地改为 M1-M3、M4-M5 两阶段门控 |
