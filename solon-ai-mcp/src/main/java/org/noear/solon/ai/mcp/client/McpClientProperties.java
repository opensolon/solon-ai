/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.mcp.client;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitUrlRequest;
import io.modelcontextprotocol.modern.McpSchema.ProgressParams;
import io.modelcontextprotocol.modern.client.McpClient.SyncBuilder;
import io.modelcontextprotocol.modern.client.McpSyncElicitationHandler;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import io.modelcontextprotocol.modern.client.transport.WebRxModernClientTransport.RequestCustomizer;
import io.modelcontextprotocol.spec.McpSchema;
import org.noear.solon.ai.util.ProxyDesc;
import org.noear.solon.annotation.Alias;
import org.noear.solon.net.http.HttpSslSupplier;
import org.noear.solon.net.http.HttpTimeout;
import org.noear.solon.net.http.HttpUtilsFactory;
import org.noear.solon.net.http.impl.jdk.JdkHttpUtilsFactory;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Mcp 客户端属性
 *
 * @author noear
 * @since 3.1
 */
public class McpClientProperties {
    /**
     * 客户端名称
     */
    private String name = "Solon-Mcp-Client";

    /**
     * 客户端版本号
     */
    private String version = "1.0.0";

    /**
     * 服务描述（给人和模型看的功能说明；不参与连接，也不作为 clientInfo 上报）
     */
    private String description;

    /**
     * 通道（传输方式）
     */
    @Alias("type")
    private String channel;
    @Alias("channel")
    private String type;

    /**
     * 协议（legacy、modern 或 auto；不填为 auto：先探测新协议 2026-07-28，不支持时回退旧协议；sse 通道固定为 legacy）
     *
     * @since 4.3
     */
    private String protocol;

    /**
     * 自动协商时新协议探测的限时（不填为 min(5 秒, timeout / 2)，与 ZCode 一致）
     *
     * @since 4.3
     */
    private Duration probeTimeout;

    /**
     * http 接口完整地址
     */
    private String url;

    /**
     * http 请求头信息
     */
    private final Map<String, String> headers = new LinkedHashMap<>();

    /**
     * 超时
     */
    private Duration timeout = Duration.ofSeconds(30); // Default timeout

    /**
     * http 超时（默认随 timeout）
     */
    private HttpTimeout httpTimeout;

    /**
     * http 代理简单描述
     */
    protected ProxyDesc httpProxy;

    /**
     * http 代理实例
     */
    private Proxy httpProxyInstance;

    /**
     * http ssl 提供者
     */
    private HttpSslSupplier httpSsl;

    /**
     * http 工厂
     */
    private HttpUtilsFactory  httpFactory = JdkHttpUtilsFactory.getInstance();

    /**
     * mcp 请求超时（默认随 timeout）
     */
    private Duration requestTimeout;

    /**
     * mcp 初始化超时（默认随 timeout）
     */
    private Duration initializationTimeout;


    /**
     * mcp 心跳间隔（辅助自动重连，默认不启用）
     */
    private Duration heartbeatInterval = null; //Duration.ofSeconds(30);

    /**
     * mcp 缓存秒数
     */
    private int cacheSeconds = 30; // Default timeout

    /**
     * 一次完整调用的超时（新协议：含多轮往返与等待用户输入；默认不限）
     *
     * @since 4.3
     */
    private Duration callTimeout;

    /**
     * 是否保持 subscriptions/listen 监听（新协议：服务端变更时自动失效本地列表缓存）
     *
     * @since 4.3
     */
    private boolean listen;

    /**
     * 监听断开后的重连间隔（新协议）
     *
     * @since 4.3
     */
    private Duration listenRetryInterval = Duration.ofSeconds(5);

    /**
     * 服务端参数（用于 stdio）
     *
     * @deprecated 3.5
     */
    @Deprecated
    private McpServerParameters serverParameters;


    /// ////////////
    /**
     * stdio 命令
     */
    private String command;
    /**
     * stdio 参数
     */
    private List<String> args = new ArrayList<>();
    /**
     * stdio 命令环境变量
     */
    private Map<String, String> env = new HashMap<>();


    /// ///////////////////////


    private transient Consumer<McpClient.AsyncSpec> clientCustomizer;
    private transient Function<List<McpSchema.Tool>, Mono<Void>> toolsChangeConsumer;
    private transient Function<List<McpSchema.Resource>, Mono<Void>> resourcesChangeConsumer;
    private transient Function<List<McpSchema.ResourceContents>, Mono<Void>> resourcesUpdateConsumer;
    private transient Function<List<McpSchema.Prompt>, Mono<Void>> promptsChangeConsumer;

    //新协议（2026-07-28）专属，只在实际使用新协议时生效
    private transient McpSyncElicitationHandler<ElicitFormRequest> formElicitation;
    private transient McpSyncElicitationHandler<ElicitUrlRequest> urlElicitation;
    private transient Consumer<ProgressParams> progress;
    private transient Supplier<McpTransportContext> transportContextProvider;
    private final transient List<RequestCustomizer> requestCustomizers = new ArrayList<>();
    private transient Consumer<SubscriptionEvent> changeListener;
    private transient Consumer<SyncBuilder> modernClientCustomizer;


    public McpClientProperties() {
        //用于序列化
    }

    public McpClientProperties then(Consumer<McpClientProperties> consumer){
        consumer.accept(this);
        return this;
    }

    /// ///////////////////

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    /**
     * @since 4.2.0
     */
    public String getDescription() {
        return description;
    }

    /**
     * @since 4.2.0
     */
    public void setDescription(String description) {
        this.description = description;
    }

    public String getChannel() {
        if (type != null) {
            return type;
        }

        return channel;
    }

    public void setChannel(String channel) {
        this.type = channel;
        this.channel = channel;
    }

    /**
     * @since 4.3
     */
    public String getProtocol() {
        return protocol;
    }

    /**
     * @since 4.3
     */
    public void setProtocol(String protocol) {
        this.protocol = protocol;
    }

    /**
     * @since 4.3
     */
    public Duration getProbeTimeout() {
        return probeTimeout;
    }

    /**
     * @since 4.3
     */
    public void setProbeTimeout(Duration probeTimeout) {
        this.probeTimeout = probeTimeout;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }

    public void setHeaders(Map<String, String> headers) {
        this.headers.putAll(headers);
    }

    public Duration getTimeout() {
        return timeout;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }

    public HttpTimeout getHttpTimeout() {
        return httpTimeout;
    }

    public void setHttpTimeout(HttpTimeout httpTimeout) {
        this.httpTimeout = httpTimeout;
    }

    public Proxy getHttpProxy() {
        if (httpProxyInstance == null) {
            if (httpProxy != null) {
                httpProxyInstance = new Proxy(
                        Proxy.Type.valueOf(httpProxy.type),
                        new InetSocketAddress(httpProxy.host, httpProxy.port));
            }
        }

        return httpProxyInstance;
    }

    public void setHttpProxy(Proxy httpProxy) {
        this.httpProxyInstance = httpProxy;
        this.httpProxy = null;
    }

    public void setHttpSsl(HttpSslSupplier httpSslSupplier) {
        this.httpSsl = httpSslSupplier;
    }

    public HttpSslSupplier getHttpSsl() {
        return httpSsl;
    }

    public void setHttpFactory(HttpUtilsFactory httpFactory) {
        this.httpFactory = httpFactory;
    }

    public HttpUtilsFactory getHttpFactory() {
        return httpFactory;
    }

    public Duration getRequestTimeout() {
        return requestTimeout;
    }

    public void setRequestTimeout(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
    }

    public Duration getInitializationTimeout() {
        return initializationTimeout;
    }

    public void setInitializationTimeout(Duration initializationTimeout) {
        this.initializationTimeout = initializationTimeout;
    }

    public Duration getHeartbeatInterval() {
        return heartbeatInterval;
    }

    public void setHeartbeatInterval(Duration heartbeatInterval) {
        this.heartbeatInterval = heartbeatInterval;
    }


    public int getCacheSeconds() {
        return cacheSeconds;
    }

    public void setCacheSeconds(int cacheSeconds) {
        this.cacheSeconds = cacheSeconds;
    }

    /**
     * @since 4.3
     */
    public Duration getCallTimeout() {
        return callTimeout;
    }

    /**
     * @since 4.3
     */
    public void setCallTimeout(Duration callTimeout) {
        this.callTimeout = callTimeout;
    }

    /**
     * @since 4.3
     */
    public boolean isListen() {
        return listen;
    }

    /**
     * @since 4.3
     */
    public void setListen(boolean listen) {
        this.listen = listen;
    }

    /**
     * @since 4.3
     */
    public Duration getListenRetryInterval() {
        return listenRetryInterval;
    }

    /**
     * @since 4.3
     */
    public void setListenRetryInterval(Duration listenRetryInterval) {
        if (listenRetryInterval != null) {
            this.listenRetryInterval = listenRetryInterval;
        }
    }

    /**
     * @deprecated 3.5 {@link #getCommand()}
     */
    @Deprecated
    public McpServerParameters getServerParameters() {
        return serverParameters;
    }

    /**
     * @deprecated 3.5 {@link #setCommand(String)}
     */
    @Deprecated
    public void setServerParameters(McpServerParameters serverParameters) {
        this.serverParameters = serverParameters;
    }


    /// ///////////////////////
    /// for studio

    public String getCommand() {
        if (serverParameters != null) {
            return serverParameters.getCommand();
        }

        return command;
    }

    public void setCommand(String command) {
        this.serverParameters = null;
        this.command = command;
    }

    public List<String> getArgs() {
        if (serverParameters != null) {
            return serverParameters.getArgs();
        }

        return args;
    }

    public void setArgs(List<String> args) {
        this.serverParameters = null;

        this.args = args;
    }

    public Map<String, String> getEnv() {
        if (serverParameters != null) {
            return serverParameters.getEnv();
        }

        return env;
    }

    public void setEnv(Map<String, String> env) {
        this.serverParameters = null;

        this.env = env;
    }

    public void setClientCustomizer(Consumer<McpClient.AsyncSpec> clientCustomizer) {
        this.clientCustomizer = clientCustomizer;
    }

    public Consumer<McpClient.AsyncSpec> getClientCustomizer() {
        return clientCustomizer;
    }

    public void setToolsChangeConsumer(Function<List<McpSchema.Tool>, Mono<Void>> toolsChangeConsumer) {
        this.toolsChangeConsumer = toolsChangeConsumer;
    }

    public Function<List<McpSchema.Tool>, Mono<Void>> getToolsChangeConsumer() {
        return toolsChangeConsumer;
    }

    public void setResourcesChangeConsumer(Function<List<McpSchema.Resource>, Mono<Void>> resourcesChangeConsumer) {
        this.resourcesChangeConsumer = resourcesChangeConsumer;
    }

    public Function<List<McpSchema.Resource>, Mono<Void>> getResourcesChangeConsumer() {
        return resourcesChangeConsumer;
    }

    public void setResourcesUpdateConsumer(Function<List<McpSchema.ResourceContents>, Mono<Void>> resourcesUpdateConsumer) {
        this.resourcesUpdateConsumer = resourcesUpdateConsumer;
    }

    public Function<List<McpSchema.ResourceContents>, Mono<Void>> getResourcesUpdateConsumer() {
        return resourcesUpdateConsumer;
    }

    public void setPromptsChangeConsumer(Function<List<McpSchema.Prompt>, Mono<Void>> promptsChangeConsumer) {
        this.promptsChangeConsumer = promptsChangeConsumer;
    }

    public Function<List<McpSchema.Prompt>, Mono<Void>> getPromptsChangeConsumer() {
        return promptsChangeConsumer;
    }

    /// ///////////////////////
    /// for modern

    /**
     * 表单式 elicitation 处理器（新协议：服务端要求用户填写表单时调用，回答后自动重发同一请求）
     *
     * @since 4.3
     */
    public void setFormElicitation(McpSyncElicitationHandler<ElicitFormRequest> formElicitation) {
        this.formElicitation = formElicitation;
    }

    public McpSyncElicitationHandler<ElicitFormRequest> getFormElicitation() {
        return formElicitation;
    }

    /**
     * URL 式 elicitation 处理器（新协议：服务端要求用户打开链接时调用）
     *
     * @since 4.3
     */
    public void setUrlElicitation(McpSyncElicitationHandler<ElicitUrlRequest> urlElicitation) {
        this.urlElicitation = urlElicitation;
    }

    public McpSyncElicitationHandler<ElicitUrlRequest> getUrlElicitation() {
        return urlElicitation;
    }

    /**
     * 进度监听（新协议）
     *
     * @since 4.3
     */
    public void setProgress(Consumer<ProgressParams> progress) {
        this.progress = progress;
    }

    public Consumer<ProgressParams> getProgress() {
        return progress;
    }

    /**
     * 调用身份（传输上下文）提供者（新协议；配合请求定制器把身份写入请求头）
     *
     * @since 4.3
     */
    public void setTransportContextProvider(Supplier<McpTransportContext> transportContextProvider) {
        this.transportContextProvider = transportContextProvider;
    }

    public Supplier<McpTransportContext> getTransportContextProvider() {
        return transportContextProvider;
    }

    /**
     * 添加请求定制器（新协议，仅 http；如按调用身份添加鉴权头）
     *
     * @since 4.3
     */
    public void addRequestCustomizer(RequestCustomizer customizer) {
        if (customizer != null) {
            requestCustomizers.add(customizer);
        }
    }

    public List<RequestCustomizer> getRequestCustomizers() {
        return requestCustomizers;
    }

    /**
     * 变更事件监听（新协议，需 listen=true）
     *
     * @since 4.3
     */
    public void setChangeListener(Consumer<SubscriptionEvent> changeListener) {
        this.changeListener = changeListener;
    }

    public Consumer<SubscriptionEvent> getChangeListener() {
        return changeListener;
    }

    /**
     * 新协议 SDK 客户端构建定制
     *
     * @since 4.3
     */
    public void setModernClientCustomizer(Consumer<SyncBuilder> modernClientCustomizer) {
        this.modernClientCustomizer = modernClientCustomizer;
    }

    public Consumer<SyncBuilder> getModernClientCustomizer() {
        return modernClientCustomizer;
    }

    /// ///////////////////////

    /**
     * 预备
     */
    public void prepare() {
        if (timeout == null) {
            timeout = Duration.ofSeconds(30);
        }

        if (httpTimeout == null) {
            httpTimeout = HttpTimeout.of((int) timeout.getSeconds());
        }

        if (initializationTimeout == null) {
            initializationTimeout = timeout;
        }

        if (requestTimeout == null) {
            requestTimeout = timeout;
        }
    }

    @Override
    public String toString() {
        return "McpClientProperties{" +
                "name='" + name + '\'' +
                ", version='" + version + '\'' +
                ", channel='" + channel + '\'' +
                ", protocol='" + protocol + '\'' +
                ", url='" + url + '\'' +
                ", headers=" + headers +
                ", timeout=" + timeout +
                ", httpTimeout=" + httpTimeout + //默认随 timeout
                ", httpProxy=" + getHttpProxy() +
                ", requestTimeout=" + requestTimeout + //默认随 timeout
                ", initializationTimeout=" + initializationTimeout + //默认随 timeout
                ", heartbeatInterval=" + heartbeatInterval +
                ", command='" + command + '\'' +
                ", args=" + args +
                ", env=" + env +
                '}';
    }
}
