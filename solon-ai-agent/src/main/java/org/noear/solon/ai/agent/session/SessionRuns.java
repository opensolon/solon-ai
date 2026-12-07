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
package org.noear.solon.ai.agent.session;

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.lang.Internal;
import org.noear.solon.lang.Preview;
import reactor.core.Disposable;
import reactor.core.Disposables;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 会话运行句柄登记表（框架侧所有权的唯一实现）。
 *
 * <p>此前「取消一个正在跑的任务」要求宿主在自己的订阅代码里把句柄写进
 * {@code session.attrs().put("disposable", ...)}，框架才知道去停谁。这个约定是字符串级的、
 * 无编译期约束、写错即静默失效。本类把登记权收归框架：{@code ReActRequest#stream()} 订阅时
 * 自动登记，结束时自动按值注销，宿主不再需要触碰任何 attrs key。</p>
 *
 * <p><b>多流语义</b>：一个会话上允许并存多条流（HITL 续流、命令触发的任务、连发输入）。
 * 因此这里持有的是句柄<b>集合</b>（{@link Disposable.Composite}），注销一律按值（身份）删除
 * —— 无条件清槽位会让先结束的那条流把槽位摘空，此后仍在跑的流再也无法取消。</p>
 *
 * <p><b>取消的时序</b>：取消总发生在两处窗口之一，本类两者都覆盖：</p>
 * <ul>
 *   <li><b>已订阅</b>：句柄就在当前 composite 里，{@code dispose()} 直接生效。</li>
 *   <li><b>已创建、未订阅</b>：宿主持有请求、把订阅调度到了别的线程。此时先把当前 composite
 *       置为「已取消」并换上新 composite，随后到来的 {@code add} 会被 Composite 立即 dispose
 *       —— 这是 {@link Disposable.Composite} 自带的能力，不需要额外判空。</li>
 * </ul>
 * <p>另配一个取消代数（{@link #cancelCount}），让 {@link #attach(AgentSession, Disposable, int)}
 * 能明确回答「本次运行是否已在调度期间被取消」，调用方据此放弃订阅而不是开一条幽灵流。</p>
 *
 * @author noear
 * @since 4.2
 */
@Preview("4.2")
public final class SessionRuns {
    /** 运行句柄集合的会话属性 key（本类私有，不构成对外契约） */
    private static final String ATTR_RUNS = "_session_runs_";

    /** 不校验取消代数 */
    public static final int NO_GEN = -1;

    private SessionRuns() {
    }

    /**
     * 登记一个运行句柄（不校验取消代数）。
     *
     * <p>要求 {@code run.isDisposed()} 可信：句柄若被登记到已取消的槽位会立即 dispose，
     * 本方法据此判定「未真正生效」。 {@code Subscription::cancel} 这类方法引用不满足该前提，
     * 需包一层带状态的 {@link Disposable}。</p>
     *
     * @return true = 已登记；false = 参数为空，或该次运行此前已被取消（句柄已 dispose）
     */
    public static boolean attach(AgentSession session, Disposable run) {
        return attach(session, run, NO_GEN);
    }

    /**
     * 登记一个运行句柄，并校验取消代数。
     *
     * @param gen 流创建时取的 {@link #cancelCount(AgentSession)}；{@link #NO_GEN} 表示不校验
     * @return true = 已登记；false = 该次运行已被取消（句柄已 dispose）
     */
    public static boolean attach(AgentSession session, Disposable run, int gen) {
        return attach(session, run, gen, false);
    }

    /** 保留独占轮次的忙态，直到执行线程实际退出；显式抢占仍沿用原有语义。 */
    @Internal
    public static boolean attach(AgentSession session, Disposable run, int gen, boolean retainUntilExit) {
        if (session == null || run == null) {
            return false;
        }

        Runs runs = runsOf(session, true);

        // 整个「校验 + 入槽」必须在同一临界区：
        // 否则取消可能恰好插在 running.add 与 actives.add 之间 —— 句柄已被换槽 dispose，
        // 却仍被记进 actives，activeCount 永久 > 0，会话从此误判为忙碌（Stop 再也取消不掉）。
        synchronized (runs) {
            if (gen == NO_GEN || runs.cancels.get() <= gen) {
                // cancel 先换槽、再释放旧槽；锁内的当前槽不会触发 dispose。
                if (run.isDisposed()) {
                    return false;
                }
                runs.running.add(run);
                runs.actives.add(run);
                if (retainUntilExit) {
                    runs.retainUntilExit.add(run);
                }
                return true;
            }
        }
        // 拒绝路径的句柄也可能回调会话，不能持 Runs 锁调用。
        disposeQuietly(run);
        return false;
    }

    /**
     * 登记一个联动句柄：会话被取消（{@link #cancelAll} / {@link #claim} / {@link #cancelActive}）时随之 dispose，
     * 但它不是运行流：不计入 {@link #activeCount} / {@link #isBusy}，只有联动句柄时取消也不算「确有活跃流被停掉」。
     *
     * <p>用于「会话被停止时顺带停掉挂在它名下、运行句柄却登记在别处的工作」（如与父代理同线程跑的子代理）。
     * 用完必须 {@link #detach} 注销。</p>
     *
     * @param gen 基准取消代数；{@link #NO_GEN} 表示不校验
     * @return true = 已登记；false = 参数为空，或自基准以来已被取消（句柄已就地 dispose）
     * @since 4.2
     */
    public static boolean attachLinked(AgentSession session, Disposable link, int gen) {
        if (session == null || link == null) {
            return false;
        }

        Runs runs = runsOf(session, true);

        synchronized (runs) {
            if (gen == NO_GEN || runs.cancels.get() <= gen) {
                if (link.isDisposed()) {
                    return false;
                }
                // 只进取消槽，不进 actives：随取消联动，不算运行流
                runs.running.add(link);
                return true;
            }
        }
        disposeQuietly(link);
        return false;
    }

    /**
     * 按值注销一个运行句柄（或联动句柄）：只摘自己那一条，不影响同一会话上仍在跑的其他流。
     */
    public static void detach(AgentSession session, Disposable run) {
        Runs runs = runsOf(session, false);
        if (runs == null || run == null) {
            return;
        }

        synchronized (runs) {
            runs.actives.remove(run);
            runs.retainUntilExit.remove(run);
            runs.stopping.remove(run);
            runs.running.remove(run);
        }
    }

    /**
     * 当前会话上未结束的运行流数量。
     *
     * <p>以登记表为准（attach 入、detach 出），不探测句柄自身的 isDisposed：
     * 句柄可能是 {@code Subscription::cancel} 这类方法引用，其 isDisposed 语义不可靠。</p>
     */
    public static int activeCount(AgentSession session) {
        Runs runs = runsOf(session, false);
        if (runs == null) {
            return 0;
        }
        synchronized (runs) {
            return runs.actives.size() + runs.stopping.size();
        }
    }

    /**
     * 会话当前是否有正在执行的流。
     */
    public static boolean isBusy(AgentSession session) {
        return activeCount(session) > 0;
    }

    /**
     * 当前取消代数。
     *
     * <p>宿主把订阅调度到别的线程时，用它在调度前取基准值，订阅前传给
     * {@link #attach(AgentSession, Disposable, int)} 即可覆盖「取消早于订阅」的窗口。</p>
     */
    public static int cancelCount(AgentSession session) {
        Runs runs = runsOf(session, false);
        return runs == null ? 0 : runs.cancels.get();
    }

    /**
     * 自给定代数以来是否发生过取消。
     */
    public static boolean isCancelledSince(AgentSession session, int gen) {
        return cancelCount(session) > gen;
    }

    /**
     * 自给定代数以来是否发生过「认领停止」（{@link #claim}，即宿主的停止：收尾答复由停止方补写）。
     *
     * <p>用于区分停止的来源：{@link #claim} 是停止；{@link #cancelAll} / {@link #cancelActive} 是程序停流
     * （如新输入顶掉旧轮次），不补收尾答复。</p>
     *
     * @param gen 流创建时取的 {@link #cancelCount(AgentSession)}
     * @since 4.2.0
     */
    public static boolean isClaimedSince(AgentSession session, int gen) {
        Runs runs = runsOf(session, false);
        return runs != null && runs.claimGen > gen;
    }

    /**
     * 取消会话上全部运行流（推进取消代数）。
     *
     * <p>实现是「换槽 + 停旧槽」：先原子换成新的空 composite，再 dispose 旧的。
     * 换槽与取消之间不存在「取消了却仍能被 add 进来」的空隙，正因如此，
     * 「已创建、未订阅」的流在随后 attach 时会直接落到已取消的槽上。</p>
     *
     * <p><b>返回 false 不代表什么都没发生</b>：取消代数依然推进。宿主可能刚把订阅
     * 调度到别的线程、句柄尚未登记，此刻的取消必须能拦住那条「随后才到」的流，
     * 否则会出现一条取消不掉的幽灵流。因此不要把 false 当作「用户可以重试」的依据。</p>
     *
     * <p><b>取消依赖执行线程可中断</b>：本方法只能「尽力让任务停下来」——句柄的实现是
     * 向执行线程发中断，而不是强制杀线程。若任务卡在不可中断的阻塞（socket 读、native 调用、
     * 同步锁）上，它会在该阻塞点返回后才看到中断，期间不会停止。这是有意的取舍：
     * 任务可能持续数天，用超时强行切断会把「还在正常干活」误判为失败；
     * 所以宁可让取消是「请求」，也不做成「处决」。宿主如需硬保证，应自行给具体 IO 设超时。</p>
     *
     * @return true = 确有活跃流被停掉；false = 当时没有活跃流（但取消代数已推进）
     */
    public static boolean cancelAll(AgentSession session) {
        Disposable.Composite claimed = cancel(session, true, false);
        if (claimed == null) {
            return false;
        }
        disposeQuietly(claimed);
        return true;
    }

    /**
     * 原子认领会话上全部运行流（推进取消代数），返回被摘下的句柄集合。
     *
     * <p>「判定忙碌」与「摘下句柄」必须是同一个原子动作，否则两个并发的 Stop 会都看到忙碌、
     * 都走到后续的持久化与回执上（重复写取消消息、重复领 IM 终态）。
     * 本方法返回非空只对第一个调用者成立，语义等价于原实现的 {@code attrs().remove(...)}。</p>
     *
     * <p>返回值是框架自己的 {@link Claim}（而非 Reactor 类型）：调用方只欠一个「用完释放」，
     * 用 try-with-resources 或 {@code close()} 均可，不必知道句柄内部是谁的实现。</p>
     *
     * @return 被认领的句柄集合；null = 当时没有活跃流（但取消代数已推进）
     */
    public static Claim claim(AgentSession session) {
        Disposable.Composite claimed = cancel(session, true, true);
        return claimed == null ? null : new Claim(claimed);
    }

    /**
     * 已认领的运行句柄集合。
     *
     * <p>存在意义是把 Reactor 类型关在框架内：宿主表达的是「我领了一段需要停下来并释放的东西」，
     * 而不是「我拿到了一个 Disposable」。语义上是一个必须关闭的凭证，故实现 {@link AutoCloseable}。</p>
     *
     * <p>闲等释放（{@link #close()}）与 {@link #dispose()} 等价，且可重复调用：
     * 底层 {@link Disposable.Composite#dispose()} 本身幂等。</p>
     */
    public static final class Claim implements AutoCloseable {
        private final Disposable.Composite runs;

        private Claim(Disposable.Composite runs) {
            this.runs = runs;
        }

        /** 释放（停掉）已认领的全部运行流。 */
        public void dispose() {
            disposeQuietly(runs);
        }

        @Override
        public void close() {
            dispose();
        }
    }

    /**
     * 只停掉当前运行流，不推进取消代数。
     *
     * <p>用于「新输入顶掉旧轮次」这类场景：旧流要停，但正要开始的新流不能被当成被取消的那一轮。</p>
     *
     * @return true = 确有活跃流被停掉
     */
    public static boolean cancelActive(AgentSession session) {
        Disposable.Composite claimed = cancel(session, false, false);
        if (claimed == null) {
            return false;
        }
        disposeQuietly(claimed);
        return true;
    }

    private static Disposable.Composite cancel(AgentSession session, boolean advanceGen, boolean claim) {
        Runs runs = runsOf(session, true);
        if (runs == null) {
            return null;
        }

        Disposable.Composite old;
        final boolean hadActive;
        synchronized (runs) {
            if (advanceGen) {
                runs.cancels.incrementAndGet();
            }
            if (claim) {
                //先于 dispose 记下：句柄被停时据此判定是「停止」还是程序停流
                runs.claimGen = runs.cancels.get();
            }

            hadActive = runs.actives.isEmpty() == false;

            if (runs.running.size() == 0) {
                // 没有活跃流：不换槽（换掉会让随后到来的 attach 落到已取消槽位）
                old = null;
            } else {
                old = runs.running;
                runs.running = Disposables.composite();
            }

            // 停止只认领一次；仍在退出的独占轮次继续计入忙态，但不再被后续停止认领。
            if (advanceGen) {
                runs.stopping.addAll(runs.retainUntilExit);
            }
            runs.retainUntilExit.clear();
            runs.actives.clear();
        }

        if (old != null && hadActive == false) {
            // 只有联动句柄（attachLinked）：就地停掉，但不算「确有活跃流」
            disposeQuietly(old);
            return null;
        }

        return old;
    }

    private static void disposeQuietly(Disposable run) {
        try {
            run.dispose();
        } catch (Throwable ignored) {
            // 取消是尽力而为：单个句柄的取消失败不得影响其余句柄
        }
    }

    /**
     * 取得（或创建）会话的运行登记槽。
     *
     * <p>槽位一旦建立就不移除：它同时承载取消代数，每会话一个对象，无累积风险。</p>
     */
    private static Runs runsOf(AgentSession session, boolean create) {
        if (session == null) {
            return null;
        }

        Object value = session.attrs().get(ATTR_RUNS);
        if (value instanceof Runs) {
            return (Runs) value;
        }

        if (create == false) {
            return null;
        }

        Runs created = new Runs();
        Object old = session.attrs().putIfAbsent(ATTR_RUNS, created);
        return old instanceof Runs ? (Runs) old : created;
    }

    /**
     * 单个会话的运行登记槽。
     */
    private static final class Runs {
        /** 活跃运行句柄；取消时整体替换，替换后的旧槽处于已 dispose 状态 */
        volatile Disposable.Composite running = Disposables.composite();
        /** 同集合的镜像，用于「排除已自行结束的句柄」的精确计数（Composite 不提供遍历） */
        final CopyOnWriteArrayList<Disposable> actives = new CopyOnWriteArrayList<>();
        final Set<Disposable> retainUntilExit = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<Disposable> stopping = Collections.newSetFromMap(new IdentityHashMap<>());
        /** 取消代数：每次 cancelAll 自增 */
        final AtomicInteger cancels = new AtomicInteger();
        /** 最近一次认领停止（claim）时的取消代数 */
        volatile int claimGen;
    }
}
