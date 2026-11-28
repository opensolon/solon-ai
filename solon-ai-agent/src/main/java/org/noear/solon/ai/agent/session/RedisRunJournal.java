/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.agent.session;

import org.noear.redisx.RedisClient;
import org.noear.redisx.plus.RedisList;
import org.noear.solon.ai.agent.history.RunJournal;
import org.noear.solon.ai.chat.message.ChatMessage;

import java.util.*;

/**
 * Redis 旁路日志：每轮一个列表 {@code <sessionId>:journal:<runId>}，另有索引列表 {@code <sessionId>:journal:index}
 *
 * @author noear
 * @since 4.2.0
 */
class RedisRunJournal implements RunJournal {
    private final RedisClient redisClient;
    private final String keyPrefix;
    private final String indexKey;

    RedisRunJournal(String sessionId, RedisClient redisClient) {
        this.redisClient = Objects.requireNonNull(redisClient, "redisClient");
        this.keyPrefix = Objects.requireNonNull(sessionId, "sessionId") + ":journal:";
        this.indexKey = keyPrefix + "index";
    }

    @Override
    public synchronized void append(String runId, List<ChatMessage> batch) {
        if (runId == null || batch == null || batch.isEmpty()) {
            return;
        }

        List<String> lines = new ArrayList<>(batch.size());
        for (ChatMessage msg : batch) {
            lines.add(ChatMessage.toJson(msg));
        }

        RedisList run = redisClient.getList(keyPrefix + runId);
        if (run.size() == 0) {
            //一轮的第一批才登记索引（不每批读全量索引）
            redisClient.getList(indexKey).add(runId);
        }
        run.addAll(lines);
    }

    @Override
    public synchronized List<ChatMessage> load(String runId) {
        List<ChatMessage> list = new ArrayList<>();
        if (runId == null) {
            return list;
        }

        List<String> lines = redisClient.getList(keyPrefix + runId).getAll();
        if (lines != null) {
            for (String json : lines) {
                list.add(ChatMessage.fromJson(json));
            }
        }
        return list;
    }

    @Override
    public synchronized void clear() {
        List<String> runIds = redisClient.getList(indexKey).getAll();
        if (runIds != null) {
            for (String runId : runIds) {
                redisClient.getList(keyPrefix + runId).clear();
            }
        }
        redisClient.getList(indexKey).clear();
    }
}
