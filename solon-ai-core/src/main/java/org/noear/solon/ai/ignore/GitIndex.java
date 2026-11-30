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
package org.noear.solon.ai.ignore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * git 索引（{@code <git 目录>/index}）里的已跟踪路径。
 *
 * <p>用途：git 的语义里<b>已跟踪的路径不会被 {@code .gitignore} 忽略</b>（{@code git add -f} 进来的文件，
 * {@code git check-ignore} 也不认为是忽略），只读规则文件的实现会把它们误判成忽略。</p>
 *
 * <p>包内实现，由 {@link GitIgnores} 使用。纯 Java，只解析 v2 / v3 / v4 的条目名，不读对象、不校验内容。
 * 索引不存在、超过 {@link #MAX_FILE_SIZE}、格式不认识，或使用了 split index（主索引只含增量）时，
 * 认出多少算多少——少认的已跟踪文件按规则判定，即退回到不看索引时的结果。</p>
 *
 * @author noear 2026-11-30
 * @since 4.2.0
 */
final class GitIndex {
    /** 读取上限：超过按空处理（避免为灰显一次读入超大索引） */
    private static final long MAX_FILE_SIZE = 64L * 1024 * 1024;
    /** 缓存的索引个数上限：超过整体清空（索引可能有几 MB，只给常用的几个仓库留位置） */
    private static final int MAX_CACHED = 16;

    static final GitIndex EMPTY = new GitIndex(new String[0]);

    private static final Map<Path, Cached> CACHE = new ConcurrentHashMap<>();

    /** 已跟踪路径（相对仓库根，{@code /} 分隔），已排序 */
    private final String[] paths;

    private GitIndex(String[] paths) {
        this.paths = paths;
    }

    /**
     * 路径本身已跟踪，或其下有已跟踪的条目。
     *
     * <p>同时覆盖：普通文件、子模块（gitlink 条目就是目录名本身）、目录（有条目以 {@code 目录/} 开头）、
     * sparse index 的目录条目（名字以 {@code /} 结尾）。</p>
     *
     * @param rel 相对仓库根的路径（{@code /} 分隔，不以 {@code /} 结尾）
     */
    boolean covers(String rel) {
        if (paths.length == 0 || rel.isEmpty()) {
            return false;
        }
        if (Arrays.binarySearch(paths, rel) >= 0) {
            return true;
        }
        // 以「rel/」开头的条目在有序数组里连续出现：第一个不小于「rel/」的就是候选
        String prefix = rel + "/";
        int at = Arrays.binarySearch(paths, prefix);
        if (at < 0) {
            at = -at - 1;
        }
        return at < paths.length && paths[at].startsWith(prefix);
    }

    // ---------------------------------------------------------------- 读取

    /** 读索引（带修改时间与大小校验的进程内缓存）；不存在或读不出来时返回 {@link #EMPTY} */
    static GitIndex load(Path file) {
        if (!file.toFile().isFile()) {
            CACHE.remove(file);
            return EMPTY;
        }
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class);
        } catch (IOException | RuntimeException e) {
            CACHE.remove(file);
            return EMPTY;
        }
        if (!attrs.isRegularFile() || attrs.size() > MAX_FILE_SIZE) {
            CACHE.remove(file);
            return EMPTY;
        }
        long mtime = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS);
        long size = attrs.size();
        Cached cached = CACHE.get(file);
        if (cached != null && cached.mtime == mtime && cached.size == size) {
            return cached.index;
        }
        GitIndex parsed;
        try {
            parsed = parse(Files.readAllBytes(file));
        } catch (IOException | RuntimeException e) {
            parsed = EMPTY;
        }
        if (CACHE.size() >= MAX_CACHED) {
            CACHE.clear();
        }
        CACHE.put(file, new Cached(mtime, size, parsed));
        return parsed;
    }

    private static final class Cached {
        final long mtime;
        final long size;
        final GitIndex index;

        Cached(long mtime, long size, GitIndex index) {
            this.mtime = mtime;
            this.size = size;
            this.index = index;
        }
    }

    /**
     * 解析索引（格式见 git 文档 gitformat-index）。
     *
     * <p>条目固定部分 62 字节（ctime 8 / mtime 8 / dev 4 / ino 4 / mode 4 / uid 4 / gid 4 / size 4 /
     * oid 20 / flags 2）；flags 的 bit14 表示后面还有 2 字节扩展标志（v3 起，如 {@code git add -N}、skip-worktree）；
     * flags 低 12 位为名字长度，{@code 0xFFF} 表示到 NUL 为止。v2 / v3 的条目按 8 字节对齐补零；
     * v4 的名字为「去掉前一条末尾若干字节（varint）+ 剩余部分 + NUL」，不对齐。
     * 遇到损坏的内容时，已解析出的部分照常返回。</p>
     */
    static GitIndex parse(byte[] data) {
        if (data.length < 12 || data[0] != 'D' || data[1] != 'I' || data[2] != 'R' || data[3] != 'C') {
            return EMPTY;
        }
        int version = readInt(data, 4);
        if (version < 2 || version > 4) {
            return EMPTY;
        }
        long count = readInt(data, 8) & 0xFFFFFFFFL;
        // 每条至少 62 字节：按文件大小封顶，防止损坏的条目数让数组一次分配过大
        int max = (int) Math.min(count, (data.length - 12) / 62);
        String[] names = new String[max];
        int n = 0;
        byte[] previous = new byte[0];
        int pos = 12;
        while (n < max && pos + 62 <= data.length) {
            int flags = readShort(data, pos + 60);
            int start = pos + 62 + ((flags & 0x4000) != 0 ? 2 : 0);
            byte[] name;
            if (version == 4) {
                long[] strip = new long[1];
                start += readVarInt(data, start, strip);
                int end = indexOfNul(data, start);
                if (end < 0 || strip[0] > previous.length) {
                    break;
                }
                int keep = previous.length - (int) strip[0];
                name = new byte[keep + (end - start)];
                System.arraycopy(previous, 0, name, 0, keep);
                System.arraycopy(data, start, name, keep, end - start);
                pos = end + 1;
            } else {
                int nameLen = flags & 0x0FFF;
                int end = nameLen == 0x0FFF ? indexOfNul(data, start) : start + nameLen;
                if (end < 0 || end > data.length) {
                    break;
                }
                name = Arrays.copyOfRange(data, start, end);
                pos += (end - pos + 8) & ~7; // 补零到 8 字节对齐（至少一个 NUL）
            }
            previous = name;
            if (name.length > 0) {
                names[n++] = stripTrailingSlash(new String(name, StandardCharsets.UTF_8));
            }
        }
        if (n == 0) {
            return EMPTY;
        }
        String[] paths = n == names.length ? names : Arrays.copyOf(names, n);
        // 不依赖索引自身的排序（git 按字节序，与 String 的比较顺序在少数字符上不同）
        Arrays.sort(paths);
        return new GitIndex(paths);
    }

    /** sparse index 的目录条目以 / 结尾：去掉后与 covers 的入参口径一致 */
    private static String stripTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static int indexOfNul(byte[] data, int from) {
        for (int i = from; i < data.length; i++) {
            if (data[i] == 0) {
                return i;
            }
        }
        return -1;
    }

    private static int readInt(byte[] data, int pos) {
        return ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16)
                | ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
    }

    private static int readShort(byte[] data, int pos) {
        return ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
    }

    /**
     * git 的变长整数（varint.c 的 {@code decode_varint}）：每字节低 7 位、最高位表示还有后续，
     * 续接时先给已有值加一。与 LEB128 不同。返回读掉的字节数，越界按结尾处理。
     */
    private static int readVarInt(byte[] data, int pos, long[] value) {
        if (pos >= data.length) {
            value[0] = 0;
            return 0;
        }
        int read = 1;
        int c = data[pos] & 0xFF;
        long val = c & 127;
        while ((c & 128) != 0 && pos + read < data.length) {
            c = data[pos + read] & 0xFF;
            read++;
            val = ((val + 1) << 7) | (c & 127);
        }
        value[0] = val;
        return read;
    }
}
