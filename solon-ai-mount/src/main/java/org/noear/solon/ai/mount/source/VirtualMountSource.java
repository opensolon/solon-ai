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
package org.noear.solon.ai.mount.source;

import org.noear.solon.lang.Preview;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * 纯虚拟视图：包装任意来源，只暴露 {@link MountSource} 的 IO 接口，隐藏本地路径与 shell 通道。
 *
 * <p>能力位去掉 {@code localPathAccessible}、{@code shellAccessible}、{@code materializable}，
 * {@link #getLocalRoot()} / {@link #getLocalPath(String)} 恒为空，其余能力（读写、删除、移动、版本、原子写）原样保留。
 * 用途：让本地目录与 db / http 来源走同一条虚拟路径（文件工具一律经 IO 接口读写），
 * 且不进入 shell 沙盒白名单（模型无法用 {@code bash} 绕过工具层直接改写）。</p>
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public class VirtualMountSource implements MountSource {
    private final MountSource target;
    private final MountCapabilities capabilities;

    /**
     * @param target 被包装的来源；不可为 null
     */
    public VirtualMountSource(MountSource target) {
        if (target == null) {
            throw new IllegalArgumentException("target must not be null");
        }
        this.target = target;

        MountCapabilities c = target.capabilities();
        this.capabilities = MountCapabilities.builder()
                .readable(c.isReadable())
                .writable(c.isWritable())
                .searchable(c.isSearchable())
                .deletable(c.isDeletable())
                .movable(c.isMovable())
                .versioned(c.isVersioned())
                .atomicWrite(c.isAtomicWrite())
                .shellAccessible(false)
                .localPathAccessible(false)
                .materializable(false)
                .build();
    }

    /**
     * 包装为纯虚拟视图（已是虚拟视图时原样返回）。
     *
     * @param source 来源；为 null 时返回 null
     */
    public static MountSource of(MountSource source) {
        if (source == null || source instanceof VirtualMountSource) {
            return source;
        }
        return new VirtualMountSource(source);
    }

    /** 被包装的来源 */
    public MountSource getTarget() {
        return target;
    }

    @Override
    public String getLocation() {
        return target.getLocation();
    }

    @Override
    public String getScheme() {
        return target.getScheme();
    }

    @Override
    public String normalize(String path) {
        return target.normalize(path);
    }

    @Override
    public MountEntry stat(String path) throws IOException {
        return target.stat(path);
    }

    @Override
    public List<MountEntry> list(String path) throws IOException {
        return target.list(path);
    }

    @Override
    public List<MountEntry> find(String path, FindOptions options) throws IOException {
        return target.find(path, options);
    }

    @Override
    public InputStream openRead(String path) throws IOException {
        return target.openRead(path);
    }

    @Override
    public OutputStream openWrite(String path, WriteOptions options) throws IOException {
        return target.openWrite(path, options);
    }

    @Override
    public byte[] readBytes(String path) throws IOException {
        return target.readBytes(path);
    }

    @Override
    public void writeBytes(String path, byte[] data, WriteOptions options) throws IOException {
        target.writeBytes(path, data, options);
    }

    @Override
    public void delete(String path) throws IOException {
        target.delete(path);
    }

    @Override
    public void move(String source, String target, MoveOptions options) throws IOException {
        this.target.move(source, target, options);
    }

    @Override
    public MountCapabilities capabilities() {
        return capabilities;
    }

    @Override
    public Optional<Path> getLocalRoot() {
        return Optional.empty();
    }

    @Override
    public Optional<Path> getLocalPath(String path) {
        return Optional.empty();
    }

    @Override
    public Optional<Path> materialize(String path, Path targetDirectory) {
        return Optional.empty();
    }

    @Override
    public String getFingerprint() {
        return target.getFingerprint();
    }

    @Override
    public void close() throws IOException {
        target.close();
    }
}
