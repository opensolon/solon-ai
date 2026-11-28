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

import org.noear.solon.ai.agent.history.RunJournal;
import org.noear.solon.ai.chat.message.ChatMessage;

import java.util.*;

/**
 * 内存型旁路日志
 *
 * @author noear
 * @since 4.2.0
 */
class InMemoryRunJournal implements RunJournal {
    private final Map<String, List<ChatMessage>> runs = new LinkedHashMap<>();

    @Override
    public synchronized void append(String runId, List<ChatMessage> batch) {
        if (runId == null || batch == null || batch.isEmpty()) {
            return;
        }
        runs.computeIfAbsent(runId, k -> new ArrayList<>()).addAll(batch);
    }

    @Override
    public synchronized List<ChatMessage> load(String runId) {
        List<ChatMessage> list = runs.get(runId);
        return list == null ? new ArrayList<>() : new ArrayList<>(list);
    }

    @Override
    public synchronized void clear() {
        runs.clear();
    }
}
