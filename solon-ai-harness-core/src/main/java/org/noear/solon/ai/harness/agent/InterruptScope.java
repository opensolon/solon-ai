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
package org.noear.solon.ai.harness.agent;

/**
 * 暂时清掉本线程的中断标志，结束时按原样还回去（有过就还，没有就不加）。
 *
 * <p>停止子任务靠打断线程（阻塞中的 IO 与模型调用只认这个），但带着中断标志写文件（NIO 通道）会抛
 * ClosedByInterruptException：落快照被拒、或替父流写宿主连接时连接被直接关掉。收尾落盘、向父流转发事件、
 * 等子任务收尾之前都要先清掉、做完还回去：</p>
 *
 * <pre>{@code
 * try (InterruptScope scope = InterruptScope.suspend()) {
 *     parentSession.updateSnapshot();
 * }
 * }</pre>
 *
 * <p>等待期间又被打断时调用 {@link #interruptedAgain()}，结束时同样会还上中断标志。
 * 只用于同一线程内的「清掉-还回」；跨方法转交（如子代理退出时清掉、由调用方还给父线程）不在此列。</p>
 *
 * @author noear
 * @since 4.3.0
 */
final class InterruptScope implements AutoCloseable {
    private boolean restore;

    private InterruptScope(boolean restore) {
        this.restore = restore;
    }

    /** 清掉本线程的中断标志（记下原值） */
    static InterruptScope suspend() {
        return new InterruptScope(Thread.interrupted());
    }

    /** 进入时本线程是否带着中断标志 */
    boolean wasInterrupted() {
        return restore;
    }

    /** 期间又被打断（如等待时收到 InterruptedException）：结束时还上中断标志 */
    void interruptedAgain() {
        restore = true;
    }

    @Override
    public void close() {
        if (restore) {
            Thread.currentThread().interrupt();
        }
    }
}
