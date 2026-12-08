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
package org.noear.solon.ai.mcp.server.manager;

import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.feature.McpAsyncResource;
import io.modelcontextprotocol.modern.server.feature.McpAsyncResourceRepository;
import io.modelcontextprotocol.modern.server.feature.McpChangeBroadcaster;
import io.modelcontextprotocol.modern.server.feature.ResourceTemplatesPage;
import io.modelcontextprotocol.modern.server.feature.ResourcesPage;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import org.noear.solon.Utils;
import org.noear.solon.ai.chat.resource.FunctionResource;
import org.noear.solon.ai.mcp.exception.McpException;
import org.noear.solon.ai.mcp.server.McpServerProperties;
import org.noear.solon.core.util.PathMatcher;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * 新协议（modern）资源注册表
 *
 * <p>同时是 Solon 的原语注册表与 SDK 的资源仓库。uri 含 '{' 的视为资源模板；
 * SDK 不会替仓库做模板匹配，{@link #find(McpRequestContext, String)} 会先精确匹配静态资源，再按模板匹配。</p>
 *
 * @author noear
 * @since 4.3
 */
public class ModernResourceRegistry implements McpPrimitivesRegistry<FunctionResource>, McpAsyncResourceRepository {
    private final Map<String, Entry> resourcesMap = new ConcurrentSkipListMap<>();
    private final Map<String, Entry> templatesMap = new ConcurrentSkipListMap<>();

    private final McpChangeBroadcaster changeBroadcaster;
    private final boolean supportsSubscribe;

    public ModernResourceRegistry(McpChangeBroadcaster changeBroadcaster, boolean supportsSubscribe) {
        this.changeBroadcaster = changeBroadcaster;
        this.supportsSubscribe = supportsSubscribe;
    }

    @Override
    public int count() {
        return resourcesMap.size() + templatesMap.size();
    }

    @Override
    public Collection<FunctionResource> all() {
        List<FunctionResource> list = new ArrayList<>();
        for (Entry entry : resourcesMap.values()) {
            list.add(entry.function);
        }
        for (Entry entry : templatesMap.values()) {
            list.add(entry.function);
        }
        return list;
    }

    @Override
    public boolean contains(String resourceUri) {
        return resourcesMap.containsKey(resourceUri) || templatesMap.containsKey(resourceUri);
    }

    @Override
    public void remove(String resourceUri) {
        Entry removed = resourcesMap.remove(resourceUri);
        if (removed == null) {
            removed = templatesMap.remove(resourceUri);
        }

        if (removed != null) {
            broadcast(new ServerChange.ResourcesListChanged());
        }
    }

    @Override
    public void add(McpServerProperties serverProps, FunctionResource functionResource) {
        try {
            McpAsyncResource resource = McpAsyncResource.of((ctx, request) ->
                    ModernResultConverter.readResource(serverProps, ctx, functionResource, request)
                            .map(McpAsyncResponse::result));

            String uri = functionResource.uri();

            if (uri.indexOf('{') < 0) {
                McpSchema.Resource.Builder builder = McpSchema.Resource.builder(uri, functionResource.name())
                        .title(functionResource.title())
                        .description(functionResource.description())
                        .mimeType(functionResource.mimeType());

                if (Utils.isNotEmpty(functionResource.meta())) {
                    builder.meta(functionResource.meta());
                }

                resourcesMap.put(uri, new Entry(functionResource, builder.build(), null, null, resource));
            } else {
                McpSchema.ResourceTemplate.Builder builder = McpSchema.ResourceTemplate.builder(uri, functionResource.name())
                        .title(functionResource.title())
                        .description(functionResource.description())
                        .mimeType(functionResource.mimeType());

                if (Utils.isNotEmpty(functionResource.meta())) {
                    builder.meta(functionResource.meta());
                }

                templatesMap.put(uri, new Entry(functionResource, null, builder.build(), PathMatcher.get(uri, false), resource));
            }

            broadcast(new ServerChange.ResourcesListChanged());
        } catch (Throwable ex) {
            throw new McpException("Resource add failed, resource: " + functionResource.uri(), ex);
        }
    }

    /**
     * 通知资源已更新（仅对订阅了该 uri 的客户端生效；需要开启 resourceSubscribe）
     */
    public void resourceUpdated(String uri) {
        broadcast(new ServerChange.ResourceUpdated(uri));
    }

    /// ///////////////////
    /// McpAsyncResourceRepository

    @Override
    public Mono<ResourcesPage> list(McpRequestContext ctx, String cursor) {
        if (cursor != null) {
            return Mono.error(ModernResultConverter.invalidCursor(cursor));
        }

        List<McpSchema.Resource> list = new ArrayList<>(resourcesMap.size());
        for (Entry entry : resourcesMap.values()) {
            list.add(entry.resource);
        }

        return Mono.just(ResourcesPage.of(list));
    }

    @Override
    public Mono<ResourceTemplatesPage> listTemplates(McpRequestContext ctx, String cursor) {
        if (cursor != null) {
            return Mono.error(ModernResultConverter.invalidCursor(cursor));
        }

        List<McpSchema.ResourceTemplate> list = new ArrayList<>(templatesMap.size());
        for (Entry entry : templatesMap.values()) {
            list.add(entry.template);
        }

        return Mono.just(ResourceTemplatesPage.of(list));
    }

    @Override
    public Mono<McpAsyncResource> find(McpRequestContext ctx, String uri) {
        Entry entry = resourcesMap.get(uri);
        if (entry != null) {
            return Mono.just(entry.handler);
        }

        for (Entry tml : templatesMap.values()) {
            if (tml.matcher.matches(uri)) {
                return Mono.just(tml.handler);
            }
        }

        return Mono.empty();
    }

    @Override
    public boolean supportsSubscribe() {
        return supportsSubscribe;
    }

    /// ///////////////////

    private void broadcast(ServerChange change) {
        if (changeBroadcaster != null) {
            changeBroadcaster.broadcast(change);
        }
    }

    private static class Entry {
        final FunctionResource function;
        final McpSchema.Resource resource;
        final McpSchema.ResourceTemplate template;
        final PathMatcher matcher;
        final McpAsyncResource handler;

        Entry(FunctionResource function, McpSchema.Resource resource, McpSchema.ResourceTemplate template,
              PathMatcher matcher, McpAsyncResource handler) {
            this.function = function;
            this.resource = resource;
            this.template = template;
            this.matcher = matcher;
            this.handler = handler;
        }
    }
}
