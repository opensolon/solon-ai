# solon-ai-mcp

Solon AI 的 MCP（Model Context Protocol）集成：用 `@ToolMapping`、`@ResourceMapping`、`@PromptMapping` 写 MCP 服务端，用 `McpClientProvider` 把 MCP 服务当作 ChatModel 的工具源（新旧协议自动协商）。

本模块同时支持 MCP 的两代协议：

* **旧协议（legacy）**：2025-11-25 及更早的规范修订版，有 `initialize` 握手与会话。
* **新协议（modern）**：[2026-07-28 规范修订版](https://modelcontextprotocol.io/specification/2026-07-28)，无状态、无握手。

两代协议可以在同一个应用里并存（不同端点），同一套 `@ToolMapping` 方法也可以同时用两种协议对外提供。

> 新协议基于 MCP Java SDK 2.2.0 的 `io.modelcontextprotocol.modern` 包（Java 8 移植版 mcp-core）。
> SDK 声明该 API 在 3.0 之前的小版本中仍可能调整，本模块的新协议适配同样属于实验性能力（@since 4.3）。

---

## 1. 依赖

```xml
<dependency>
    <groupId>org.noear</groupId>
    <artifactId>solon-ai-mcp</artifactId>
</dependency>
```

服务端还需要一个 HTTP 服务插件（如 `solon-server-smarthttp`）；stdio 方式不需要。

---

## 2. 新旧协议对比

| | 旧协议 legacy（2025-11-25 及更早） | 新协议 modern（2026-07-28） |
|---|---|---|
| 选择方式 | 服务端：`protocol` 不填（默认）；客户端：`protocol = legacy`，或自动协商（客户端缺省，见 4.1）的结果 | `protocol = McpProtocol.MODERN`；客户端也可由自动协商得到 |
| 会话与握手 | 有会话，需要 `initialize` 握手 | 无状态；每个请求在 `_meta` 里自带协议版本与客户端能力 |
| 服务发现 | `initialize` 结果 | `server/discover`（可缓存） |
| 可用的 channel | `stdio`、`sse`、`streamable`、`streamable_stateless` | `streamable`（`streamable_stateless` 视同）、`stdio` |
| HTTP 方法 | GET（SSE 流）、POST、DELETE（关闭会话） | 只有 POST；GET / DELETE 回 405 |
| 必需请求头 | 有状态时 `Mcp-Session-Id` | `Mcp-Method`、`MCP-Protocol-Version`、`Mcp-Name`（tools/call、prompts/get、resources/read） |
| 头与请求体不一致 | — | 分发前拒绝，错误码 -32020（HTTP 400） |
| 响应形式 | SSE 或 JSON | 默认 JSON；只有需要推送进度等通知时才是该请求专属的 SSE 流 |
| 服务端向客户端要输入 | 服务端主动发 elicitation / sampling / roots 请求 | 返回 `InputRequiredResult`，客户端带着答复重发同一请求（多轮往返 MRTR），`requestState` 由服务端签名防篡改 |
| 变更通知 | 基于会话推送 `list_changed` | 客户端打开 `subscriptions/listen` 长连接 |
| 缓存提示 | 无 | 列表、`resources/read`、`server/discover` 带 `ttlMs` + `cacheScope` |
| 必需客户端能力 | 无 | 缺少能力时在处理器运行前回 -32021 |
| Logging / Sampling / Roots | 支持 | 规范已弃用；本模块的新协议客户端不支持 |
| ping | 支持 | 没有 |
| 水平扩展 | 有状态时需要会话粘滞 | 任意实例都能处理任意请求；多实例需配置相同的 `requestStateSecret` |
| 适用场景 | 兼容现有客户端（Claude Desktop、Cursor 等） | 新建服务、无状态集群部署、需要用户确认/输入的工具 |

**快速选型**：要被现有的各类 MCP 客户端接入，用旧协议；新服务、要横向扩展、或者需要多轮往返的，用新协议。不确定时，两个端点都开（见 3.3）。

---

## 3. 服务端

### 3.1 旧协议

```java
@McpServerEndpoint(channel = McpChannel.STREAMABLE, mcpEndpoint = "/mcp")
public class WeatherTools {
    @ToolMapping(description = "查询天气预报")
    public String getWeather(@Param(description = "城市位置") String location) {
        return location + "：晴，14度";
    }

    @ResourceMapping(uri = "config://app-version", description = "获取应用版本号")
    public String getAppVersion() {
        return "v4.3.0";
    }

    @PromptMapping(description = "生成关于某个主题的提问")
    public Collection<ChatMessage> askQuestion(@Param(description = "主题") String topic) {
        return Arrays.asList(ChatMessage.ofUser("请解释一下'" + topic + "'的概念？"));
    }
}
```

其它 channel：`McpChannel.SSE`（旧的 HTTP+SSE）、`McpChannel.STREAMABLE_STATELESS`（无状态 streamable）、`McpChannel.STDIO`。

### 3.2 新协议

写法不变，只多一个 `protocol`：

```java
@McpServerEndpoint(channel = McpChannel.STREAMABLE,
        protocol = McpProtocol.MODERN,
        mcpEndpoint = "/mcp",
        requestStateSecret = "${mcp.requestStateSecret}")   //多实例部署时必须一致
public class WeatherTools {
    @ToolMapping(description = "查询天气预报")
    public String getWeather(@Param(description = "城市位置") String location) {
        return location + "：晴，14度";
    }

    // @ResourceMapping、@PromptMapping 同上
}
```

stdio 方式：`channel = McpChannel.STDIO, protocol = McpProtocol.MODERN`。

返回值的处理与旧协议一致（String、实体、`ToolResult`、`ResourcePack`、`Prompt`、`ChatMessage` 等都会自动转换），也可以直接返回新协议类型（`CallToolOutcome`、`ReadResourceOutcome`、`GetPromptOutcome`，含 `InputRequiredResult`）。

#### 多轮往返（MRTR）：让用户确认

新协议没有“服务端调用客户端”。需要用户输入时，返回 `InputRequiredResult`；客户端收集答复后，带着答复重发同一个请求。答复通过 `McpModernRequests` 读取：

```java
@ToolMapping(description = "预订餐桌（需要用户确认）")
public CallToolOutcome bookTable(@Param(description = "人数") int guests) {
    ElicitResult confirm = McpModernRequests.inputResponse("confirm", ElicitResult.class);

    if (confirm == null) {
        //首轮：请求用户确认
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", Collections.singletonMap("ok", Collections.singletonMap("type", "boolean")));

        return InputRequiredResult.builder()
                .elicit("confirm", ElicitFormRequest.builder("确认预订 " + guests + " 人的餐桌？", schema).build())
                .requestState("guests=" + guests)   //跨轮状态（服务端签名，客户端无法篡改）
                .build();
    }

    //重试轮：用户可能接受、拒绝或取消
    boolean booked = confirm.action() == ElicitResult.Action.ACCEPT
            && Boolean.TRUE.equals(confirm.content().get("ok"));

    return CallToolResult.builder()
            .addContent(TextContent.builder(booked ? "已预订" : "未预订").build())
            .build();
}
```

`McpModernRequests` 还提供：`requestContext()`（协议版本、客户端能力、`_meta`、传输上下文）、`clientCapabilities()`、`requestState()`、`isModern()`。在旧协议端点内调用时返回 null。

> 只能请求客户端声明过的能力（例如客户端没有表单处理器，就不能 `elicit`），否则服务端按内部错误回答。可以先检查 `McpModernRequests.clientCapabilities()`。

`Context.current()` 在新协议下照常可用（请求头、参数、`@Header` 注入等），与旧协议一致。

#### 运行时增删

```java
McpServerEndpointProvider endpoint = Solon.context().getBean("endpoint-name");

endpoint.addTool(new FunctionToolDesc("lateTool")
        .description("运行时添加的工具")
        .doHandle(args -> "late"));

endpoint.removeTool("lateTool");
```

新协议的服务本身不可变，工具/资源/提示词由可变的注册表（仓库）提供；增删时自动向 `subscriptions/listen` 上的客户端广播 `list_changed`。资源内容更新可以调用 `((ModernMcpServerHost) endpoint.getServer()).getResourceRegistry().resourceUpdated(uri)`（需开启 `resourceSubscribe`）。

需要流式进度、必需客户端能力等 SDK 原生特性的工具，可以用 `getToolRegistry().addNative(McpAsyncTool)` 直接注册 SDK 原语。

#### 返回值与执行线程

* `@ToolMapping` / `@ResourceMapping` / `@PromptMapping` 方法可以返回普通值，也可以返回 `Mono`、`CompletableFuture` 等异步结果，与旧协议一致。
* 方法在哪个线程上执行由 `modern.blocking` 决定：

| `modern.blocking` | 执行线程 | 适用 |
|---|---|---|
| `false`（默认） | `boundedElastic`，不占用 HTTP 请求线程 | 大多数场景；对应 spring-ai 的 WebFlux 传输 |
| `true` | HTTP 请求线程 | 方法依赖过滤器设置的线程变量（如安全框架的登录信息）；对应 spring-ai 的 WebMvc 传输 |

* 两种模式下 `Context.current()`、`@Header` 注入与 `McpModernRequests` 都可用（它们不依赖线程）。
* `subscriptions/listen` 始终异步处理；stdio 方式不受该开关影响，总是在 `boundedElastic` 上执行。
* 用 `addNative` 注册的 SDK 原生异步处理器在调用线程上执行，不应阻塞；需要阻塞时自行按 `ctx.isBlocking()` 决定是否 `subscribeOn(Schedulers.boundedElastic())`。

#### 编程方式构建与新协议选项

```java
McpServerEndpointProvider endpoint = McpServerEndpointProvider.builder()
        .name("weather")
        .channel(McpChannel.STREAMABLE)
        .protocol(McpProtocol.MODERN)
        .mcpEndpoint("/mcp")
        .modern(m -> {
            m.setRequestStateSecret("至少32字节的共享密钥..................");
            m.setListTtl(Duration.ofSeconds(60));          //列表可被客户端缓存 60 秒
            m.setListCacheScope(CacheScope.PUBLIC);        //与调用者无关的列表才用 PUBLIC
            m.setBlocking(true);                           //方法在请求线程上执行（默认切到 boundedElastic）
        })
        .build();

endpoint.addTool(new MethodToolProvider(new WeatherTools()));
endpoint.postStart();
```

### 3.3 新旧协议并存

```java
@McpServerEndpoint(name = "weather-modern", channel = McpChannel.STREAMABLE,
        protocol = McpProtocol.MODERN, mcpEndpoint = "/modern/mcp")
public class ModernWeatherTools { ... }

@McpServerEndpoint(name = "weather-legacy", channel = McpChannel.STREAMABLE, mcpEndpoint = "/legacy/mcp")
public class LegacyWeatherTools { ... }
```

### 3.4 安全

* 认证、授权（401/403）放在端点前面的过滤器里。新协议的请求一定带 `Mcp-Method` 与 `Mcp-Name` 头，过滤器无需读取请求体就能按方法/工具名做路由或鉴权；头与请求体不一致的请求会在分发前被拒绝。
* 防 DNS 重绑定：端点类实现 `ServerHttpHeaderValidator`（或通过 builder 的 `httpHeaderValidator(...)`）配置 `DefaultServerTransportSecurityValidator`。未配置时启动会打印警告。
* 多实例部署时，所有实例的 `requestStateSecret` 必须相同，否则多轮往返的重试请求落到其它实例上会验签失败；未配置时每个实例使用随机密钥。

---

## 4. 客户端

客户端只有一个入口：`McpClientProvider`。新旧协议的差异由它内部处理，不写 `protocol` 时自动协商。它可以直接作为 ChatModel 的工具源，也可以直接调用工具、读资源、取提示词。

### 4.1 最简用法（自动协商）

```java
McpClientProvider mcpClient = McpClientProvider.builder()
        .url("http://localhost:8080/mcp")   //远程服务；不填 channel：有 url 为 streamable，否则 stdio
        .build();                           //不填 protocol：自动协商

//本地进程服务
McpClientProvider local = McpClientProvider.builder()
        .command("npx").args("-y", "@modelcontextprotocol/server-everything")
        .build();

ChatModel chatModel = ChatModel.of("http://127.0.0.1:11434/api/chat")
        .model("qwen2.5:7b")
        .defaultToolAdd(mcpClient)
        .build();

//也可以直接调用
mcpClient.callTool("getWeather", Collections.singletonMap("location", "杭州")).getContent();
mcpClient.readResource("config://app-version").getContent();
mcpClient.getPrompt("askQuestion", Collections.singletonMap("topic", "MCP"));

mcpClient.getProtocol();   //实际使用的协议：legacy 或 modern（第一次使用前为 null）
```

自动协商与 opencode、ZCode（均基于官方 TypeScript SDK 的 `versionNegotiation: auto`）一致：

1. 构建不发生网络请求；第一次使用时用新协议的 `server/discover` 探测，限时 min(5 秒, timeout / 2)（`probeTimeout(..)` 可改）；
2. 服务端在限时内答复、且声明支持 `2026-07-28`，就用新协议（stdio 沿用探测进程）；
3. 否则（超时、HTTP 错误、JSON-RPC 错误、连接被关闭）回退旧协议并完成握手。stdio 回退时先回收探测进程，再拉起服务进程；
4. 两种协议都连不上时原样抛出旧协议的异常，不记住结果，下次使用重新协商（排错见 4.4）。

配置注入：

```yaml
solon.ai.mcp.client.demo:
  url: "http://localhost:8080/mcp"
  protocol: "auto"     # 可省；legacy / modern
```

```java
@Bean
public McpClientProvider mcpClient(@Inject("${solon.ai.mcp.client.demo}") McpClientProvider client) {
    return client;
}
```

### 4.2 固定协议

已知服务端只说某一种协议时，可以固定下来，省掉一次探测（旧协议的 stdio 服务每次启动会少起一个进程）：

```java
McpClientProvider.builder().url(..).protocol(McpProtocol.LEGACY).build();
McpClientProvider.builder().url(..).protocol(McpProtocol.MODERN).build();
```

新协议不支持 sse 通道，`channel = sse` 一律按旧协议。

### 4.3 协议专属选项

协议专属选项和其它选项写在一起，只在实际使用对应协议时生效（自动协商时两边都可以配上）：

```java
McpClientProvider mcpClient = McpClientProvider.builder()
        .url("http://localhost:8080/mcp")
        .header("Authorization", "Bearer xxx")
        //新协议：服务端要求用户确认时（多轮往返）的处理器；不配置则不声明 elicitation 能力
        .formElicitation(request -> askUser(request.message())
                ? ElicitResult.accept(Collections.singletonMap("ok", true))
                : ElicitResult.decline())
        //新协议：监听服务端变更，自动失效本地列表缓存
        .listen(true)
        .changeListener(event -> log.info("changed: {}", event))
        //旧协议：心跳（辅助自动重连）
        .heartbeatInterval(Duration.ofSeconds(30))
        .build();

mcpClient.discover();   //新协议的服务发现结果（版本、能力、instructions）；实际使用旧协议时为 null
```

| 协议 | Builder 方法 | 配置项 |
|---|---|---|
| 新协议 | `callTimeout`、`listen`、`changeListener`、`formElicitation`、`urlElicitation`、`progress`、`transportContextProvider`、`requestCustomizer`、`modernCustomize` | `callTimeout`、`listen`、`listenRetryInterval` |
| 旧协议 | `heartbeatInterval`、`initializationTimeout`、`toolsChangeConsumer` 等变更消费者、`customize` | `heartbeatInterval`、`initializationTimeout` |

处理器类选项（`formElicitation`、`changeListener` 等）只能在代码里设置。

旧协议专属方法（`getClient()`、`executeWithRetry(..)`、`callToolRequest(..)`、分页列表等）在实际使用旧协议时可用，使用新协议时抛 `UnsupportedOperationException`。新协议没有对应的 SDK 客户端出口；需要新协议的全部能力时，可以直接使用 SDK 客户端，传输用本模块的 `WebRxModernClientTransport`：

```java
WebRxModernClientTransport transport = WebRxModernClientTransport.builder("http://localhost:8080/mcp")
        .requestCustomizer((http, request, context) ->
                http.header("Authorization", "Bearer " + tokens.of(context.get("user"))))
        .build();

McpSyncClient client = McpClient.sync(transport)
        .transportContextProvider(() -> McpTransportContext.create(Collections.singletonMap("user", "alice")))
        .build();
```

> 一个客户端代表一个调用身份。服务端按调用者返回不同工具列表时，请为每个用户创建一个客户端。

### 4.4 排错

* 看实际协议：`mcpClient.getProtocol()`；配置的协议：`mcpClient.getProtocolMode()`（`auto` / `legacy` / `modern`）。
* 两种协议都连不上时，抛出的是旧协议的异常（按异常判断 401 等情形的代码不受影响），新协议探测失败的原因挂在上面：

```java
try {
    mcpClient.getTools();
} catch (RuntimeException e) {
    McpProtocolProbeException probe = McpProtocolProbeException.findIn(e);   //可能为 null
    log.warn("legacy: {}; modern probe: {}", e.getMessage(), probe == null ? null : probe.getMessage());
}
```

* 本地进程服务冷启动慢（如 npx 首次下载）时，调大 `timeout`；探测限时随之变化（不超过 5 秒），也可以用 `probeTimeout(..)` 单独设置。

### 4.5 mcpServers 配置

`protocol` 字段选择协议：`legacy`、`modern`、`auto`（不填即 `auto`）：

```json
{
  "mcpServers": {
    "weather": {
      "url": "http://localhost:8080/mcp"
    },
    "weather-modern": {
      "type": "streamable",
      "protocol": "modern",
      "url": "http://localhost:8080/modern/mcp"
    },
    "weather-legacy": {
      "type": "streamable",
      "protocol": "legacy",
      "url": "http://localhost:8080/legacy/mcp"
    }
  }
}
```

```java
McpClientProviders providers = McpClientProviders.fromMcpServers("classpath:mcpServers.json");

providers.getTools();                     //各服务的工具合并
providers.getProvider("weather");         //McpClientProvider（自动协商）

McpClientProvider one = McpClientProviders.fromMcpServer(params);   //单个服务
```

MCP 网关（`McpGatewayTalent.addMcpServer(name, McpServerParameters)`）与 harness 的 mcpServers 配置都走 `fromMcpServer`，规则相同。

### 4.6 示例：连接 Floo 远程 MCP 服务

[Floo](https://getfloo.com) 是供智能体构建和运行生产级 Web 应用的平台（托管、Postgres、人员与智能体登录、定时任务、文件存储），通过 MCP 管理。它的 MCP 服务是远程服务（Streamable HTTP），用 Floo API 密钥（环境变量 `FLOO_KEY`）以 Bearer 头鉴权。用 `McpClientProvider` 即可接入：

```java
McpClientProvider mcpClient = McpClientProvider.builder()
        .channel(McpChannel.STREAMABLE)
        .url("https://api.getfloo.com/mcp")
        .header("Authorization", "Bearer " + System.getenv("FLOO_KEY"))
        .build();

ChatModel chatModel = ChatModel.of(...)
        .defaultToolAdd(mcpClient)   //list_orgs、create_app、plan_deploy、get_logs、set_env_var 等工具
        .build();

//也可以直接调用
mcpClient.callTool("list_apps", Collections.emptyMap());
```

也可以写进 4.5 的 mcpServers 配置：

```json
{
  "mcpServers": {
    "floo": {
      "type": "streamable",
      "url": "https://api.getfloo.com/mcp",
      "headers": {
        "Authorization": "Bearer <your FLOO_KEY>"
      }
    }
  }
}
```

更多说明见 Floo 的 MCP 指南：https://getfloo.com/docs/guides/mcp

### 4.7 示例：连接 Magic Hour 远程 MCP 服务

[Magic Hour](https://magichour.ai) 提供图片、视频和音频的生成与编辑。它的 MCP 服务是远程服务（Streamable HTTP），用 API 密钥（在[开发者页面](https://magichour.ai/developer)创建，环境变量 `MAGIC_HOUR_API_KEY`）以 Bearer 头鉴权：

```java
McpClientProvider mcpClient = McpClientProvider.builder()
        .channel(McpChannel.STREAMABLE)
        .url("https://mcp.magichour.ai/?profile=core")   //core 只列出常用工具；去掉参数则列出全部
        .header("Authorization", "Bearer " + System.getenv("MAGIC_HOUR_API_KEY"))
        .timeout(Duration.ofSeconds(330))   //wait_for_video_project 默认最多等待 300 秒
        .build();

ChatModel chatModel = ChatModel.of(...)
        .defaultToolAdd(mcpClient)   //generate_image、edit_image、create_video_from_text、create_video_from_image 等工具
        .build();
```

生成类工具会消耗 Magic Hour 积分，并返回项目 ID，再用 `wait_for_image_project`、`wait_for_video_project` 或 `wait_for_audio_project` 取回结果。等待超时后用同一个 ID 继续等待即可，不要重新生成。

更多说明见 Magic Hour 的 MCP 指南：https://docs.magichour.ai/integration/model-context-protocol

### 4.8 示例：连接 MartLLM 远程 MCP 服务

[MartLLM](https://martllm.com/docs/mcp?ref=agent:solon-ai) 用一个账户调用多种图片、视频、音乐和语音模型。它的 MCP 服务是远程服务（Streamable HTTP），用 API 密钥（在[控制台](https://martllm.com/signup?ref=agent:solon-ai&next=/dashboard/keys)创建，环境变量 `MARTLLM_API_KEY`）以 Bearer 头鉴权：

```java
McpClientProvider mcpClient = McpClientProvider.builder()
        .channel(McpChannel.STREAMABLE)
        .url("https://api.martllm.com/mcp")
        .header("Authorization", "Bearer " + System.getenv("MARTLLM_API_KEY"))
        .timeout(Duration.ofSeconds(120))   //generate_image 直接返回图片；wait_job 每次最多等待 50 秒
        .build();

ChatModel chatModel = ChatModel.of(...)
        .defaultToolAdd(mcpClient)   //list_models、quote、generate_image、edit_image、start_video、start_music、make_speech、wait_job 等工具
        .build();
```

生成类工具从预付余额扣费。先用 `quote` 给请求报价，它不生成任何内容、也不扣费。`generate_image` 和 `edit_image` 直接返回图片链接；`start_video` 和 `start_music` 返回任务 ID，再用 `wait_job` 取回结果。`wait_job` 返回 `done` 为 false 时用同一个 ID 继续等待即可，不要重新提交。

更多说明见 MartLLM 的 MCP 指南：https://martllm.com/docs/mcp

---

## 5. 新协议配置项（`McpServerProperties.Modern`）

| 属性 | 说明 | 默认 |
|---|---|---|
| `protocol` | `legacy` 或 `modern` | `legacy` |
| `modern.supportedVersions` | 接受并在 `server/discover` 中通告的协议版本 | `2026-07-28` |
| `modern.discoverTtl` / `modern.discoverCacheScope` | `server/discover` 的缓存提示 | `0` / `PRIVATE` |
| `modern.listTtl` / `modern.listCacheScope` | 列表结果的缓存提示 | `0` / `PRIVATE` |
| `modern.keepAliveInterval` | 流式响应的保活注释间隔（0 表示关闭；仅 HTTP） | `30s` |
| `modern.maxRequestSize` | 最大请求体字节数，超出回 413（仅 HTTP） | 16 MiB |
| `modern.requestStateSecret` | 多轮往返 `requestState` 的签名密钥（建议 ≥ 32 字节） | 每实例随机 |
| `modern.requestStateTtl` | `requestState` 有效期 | `10m` |
| `modern.subscriptions` | 是否提供 `subscriptions/listen` | `true` |
| `modern.resourceSubscribe` | 是否通告按资源订阅 | `false` |
| `modern.blocking` | 方法是否在请求线程上执行（true 可见过滤器设置的线程变量；false 切到 boundedElastic；仅 HTTP） | `false` |

注解 `@McpServerEndpoint` 上可直接配置 `protocol` 与 `requestStateSecret`（都支持 `${配置}`），其余项通过 `McpServerEndpointProvider.Builder#modern(...)` 设置。

---

## 6. 从旧协议迁移到新协议

* 加上 `protocol = McpProtocol.MODERN`，`@ToolMapping` 等方法无需改动。
* 不再有 `McpAsyncServerExchange`（会话交换对象），依赖它的方法取不到该对象；改用 `McpModernRequests` 与 `Context.current()`。
* 调用中途的 `elicit` / `sample` / `roots` 改为返回 `InputRequiredResult`（多轮往返）。
* `setLoggingLevel` 与 `ping` 在新协议下无效。
* `channel = sse` 不支持新协议（启动时报错）。
* 客户端不用改：`McpClientProvider` 缺省自动协商，服务端升级后会自动用上新协议；要固定新协议时加 `.protocol(McpProtocol.MODERN)`（或在 mcpServers 配置里加 `"protocol": "modern"`），新协议专属选项见 4.3。

---

## 7. 示例与测试

* 服务端（新旧并存）：`src/test/java/demo/ai/mcp/modern/ModernServerApp.java`、`demo/ai/mcp/modern/server/*`
* 客户端：`src/test/java/demo/ai/mcp/modern/client/ModernClientDemo.java`
* 自动协商：`src/test/java/features/ai/mcp/modern/AutoProtocolNegotiationTest.java`
* 测试：`src/test/java/features/ai/mcp/modern/*`（传输层状态码、端到端调用、多轮往返、listen 变更通知、mcpServers 配置）
* 旧协议示例：`src/test/java/demo/ai/mcp/server/*`、`demo/ai/mcp/client/*`
