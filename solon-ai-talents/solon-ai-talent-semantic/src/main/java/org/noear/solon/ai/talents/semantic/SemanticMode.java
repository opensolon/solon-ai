/* Copyright 2017-2026 noear.org and authors. Licensed under the Apache License, Version 2.0. */
package org.noear.solon.ai.talents.semantic;

import org.noear.solon.lang.Preview;

/** 语义上下文加载策略。 */
@Preview("4.3.0")
public enum SemanticMode {
    /** 全量，超过预算时报错。 */
    FULL,
    /** 按当前问题选取，并提供探索工具。 */
    DYNAMIC,
    /** 全量超出预算时改为按需选取。 */
    AUTO
}
