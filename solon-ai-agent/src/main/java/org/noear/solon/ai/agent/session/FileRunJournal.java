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

import org.noear.solon.Utils;
import org.noear.solon.ai.agent.history.RunJournal;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * 文件型旁路日志：{@code <dir>/<runId>.ndjson}，每轮一个文件（目录在首次写入时创建）
 *
 * @author noear
 * @since 4.2.0
 */
class FileRunJournal implements RunJournal {
    private static final Logger LOG = LoggerFactory.getLogger(FileRunJournal.class);

    static final String SUFFIX = ".ndjson";

    private final File dir;

    FileRunJournal(File dir) {
        this.dir = Objects.requireNonNull(dir, "dir");
    }

    @Override
    public synchronized void append(String runId, List<ChatMessage> batch) {
        if (runId == null || batch == null || batch.isEmpty()) {
            return;
        }

        StringBuilder buf = new StringBuilder();
        for (ChatMessage msg : batch) {
            buf.append(ChatMessage.toJson(msg)).append('\n');
        }

        final boolean interrupted = Thread.interrupted();
        try {
            Files.createDirectories(dir.toPath());
            //一个批次一次写入，读取时遇到不完整的尾行会被丢弃
            Files.write(fileOf(runId).toPath(), buf.toString().getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        } catch (IOException e) {
            LOG.warn("Append run journal failed, run: {}, {}", runId, e.toString());
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public synchronized List<ChatMessage> load(String runId) {
        List<ChatMessage> list = new ArrayList<>();
        if (runId == null) {
            return list;
        }

        File file = fileOf(runId);
        if (file.exists() == false) {
            return list;
        }

        try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (Utils.isEmpty(line)) {
                    continue;
                }
                try {
                    list.add(ChatMessage.fromJson(line));
                } catch (Throwable e) {
                    //崩溃留下的半截行：其后的内容不可信
                    LOG.warn("Broken run journal line, run: {}, {}", runId, e.toString());
                    break;
                }
            }
        } catch (IOException e) {
            LOG.warn("Load run journal failed, run: {}, {}", runId, e.toString());
        }

        return list;
    }

    @Override
    public synchronized void clear() {
        deleteDir(dir);
    }

    private File fileOf(String runId) {
        return new File(dir, encode(runId) + SUFFIX);
    }

    private static String encode(String runId) {
        try {
            return URLEncoder.encode(runId, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 复制旁路日志目录（目录是平铺的；源目录不存在时什么都不做，目标已存在的文件会被覆盖）
     */
    static void copy(File srcDir, File dstDir) throws IOException {
        File[] files = srcDir.listFiles();
        if (files == null) {
            return;
        }

        Files.createDirectories(dstDir.toPath());
        for (File f : files) {
            if (f.isFile()) {
                Files.copy(f.toPath(), new File(dstDir, f.getName()).toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    static void deleteDir(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    deleteDir(f);
                } else if (f.delete() == false) {
                    LOG.debug("Delete run journal failed: {}", f);
                }
            }
        }
        if (dir.exists() && dir.delete() == false) {
            LOG.debug("Delete run journal dir failed: {}", dir);
        }
    }
}
