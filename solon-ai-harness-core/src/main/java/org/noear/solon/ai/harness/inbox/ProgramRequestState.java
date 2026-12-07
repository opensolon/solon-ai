/*
 * Copyright 2017-2026 noear.org and authors
 * Licensed under the Apache License, Version 2.0 (https://www.apache.org/licenses/LICENSE-2.0).
 */
package org.noear.solon.ai.harness.inbox;

/** 向宿主暴露程序收件箱请求自身的状态。 */
public interface ProgramRequestState {
    enum Attachment {
        NOT_PROGRAM, NOT_ATTACHED, ATTACHED
    }

    /** 本次尝试是否已在开流前取消或失效；仅供订阅前检查。 */
    boolean isProgramCancelled();

    /** 本请求的运行句柄是否曾成功登记，不受之后注销或占位释放影响。 */
    Attachment programAttachment();
}
