/*
 * Copyright 2017-2026 noear.org and authors
 * Licensed under the Apache License, Version 2.0 (https://www.apache.org/licenses/LICENSE-2.0).
 */
package org.noear.solon.ai.harness.agent;

/** 后台任务完成后的自动通知策略。 */
public enum TaskCompletionDelivery {
    /** 不主动开启新轮，在下一次推理前送达。 */
    QUIET,
    /** 任务完成后尝试通过程序收件箱开启新轮。 */
    WAKEUP
}
