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

import org.noear.solon.core.util.Assert;

import java.io.Serializable;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/**
 * Mcp 服务端配置参数
 *
 * @author noear
 * @since 3.1
 */
public class McpServerParameters implements Serializable {
    private String transport;
    private String type;
    // 协议（legacy 或 modern；默认 legacy）
    private String protocol;
    // 服务描述（给人和模型看的功能说明，不参与连接）
    private String description;

    private String url;
    private Map<String, String> headers = new HashMap<>();
    // 允许工具（空表示全部）
    private List<String> allowedTools = new ArrayList<>();

    // 禁用工具（空表示不禁）
    private List<String> disallowedTools = new ArrayList<>();
    private Duration timeout;

    private String command;
    private List<String> args = new ArrayList<>();
    private Map<String, String> env = new HashMap<>();
    private boolean enabled = true;

    public McpServerParameters() {
        //反序列化用
    }

    /// ////////////
    ///
    ///

    public McpServerParameters then(Consumer<McpServerParameters> build) {
        build.accept(this);
        return this;
    }

    public String getTransport() {
        return transport;
    }

    public void setTransport(String transport) {
        this.transport = transport;
    }

    public String getType() {
        return type;
    }

    public String getTypeOrTransport() {
        if (type == null) {
            return transport;
        } else {
            return type;
        }
    }

    public void setType(String type) {
        this.type = type;
    }

    /**
     * 协议（legacy 或 modern；为空表示 legacy）
     *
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
     * 服务描述（给人和模型看的功能说明，不参与连接）
     *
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

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public void setHeaders(Map<String, String> headers) {
        this.headers = headers;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }

    public void addHeaderVar(String key, String value) {
        Assert.notNull(key, "The key can not be null");
        Assert.notNull(value, "The value can not be null");

        headers.put(key, value);
    }

    public void setAllowedTools(List<String> allowedTools) {
        this.allowedTools = allowedTools;
    }

    public void addAllowedTool(String toolName){
        Assert.notNull(toolName, "The toolName can not be null");

        allowedTools.add(toolName);
    }

    public List<String> getAllowedTools() {
        return allowedTools;
    }

    public void setDisallowedTools(List<String> disallowedTools) {
        this.disallowedTools = disallowedTools;
    }

    public void addDisallowedTool(String toolName){
        Assert.notNull(toolName, "The toolName can not be null");

        disallowedTools.add(toolName);
    }

    public List<String> getDisallowedTools() {
        return disallowedTools;
    }

    public Duration getTimeout() {
        return timeout;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }

    /// ////////////

    public String getCommand() {
        return command;
    }

    public void setCommand(String command) {
        Assert.notNull(command, "The command can not be null");

        this.command = command;
    }

    public List<String> getArgs() {
        return args;
    }

    public void setArgs(List<String> args) {
        Assert.notNull(args, "The args can not be null");

        this.args = args;
    }

    public void addArgVar(String arg) {
        Assert.notNull(arg, "The arg can not be null");
        this.args.add(arg);
    }

    public Map<String, String> getEnv() {
        return env;
    }

    public void setEnv(Map<String, String> env) {
        this.env = env;
    }

    public void addEnvVar(String key, String value) {
        Assert.notNull(key, "The key can not be null");
        Assert.notNull(value, "The value can not be null");

        this.env.put(key, value);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

}