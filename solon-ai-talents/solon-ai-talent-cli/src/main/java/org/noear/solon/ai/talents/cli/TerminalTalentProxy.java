package org.noear.solon.ai.talents.cli;

import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.talent.Talent;
import org.noear.solon.ai.chat.talent.TalentMetadata;
import org.noear.solon.ai.chat.tool.FunctionTool;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * TerminalTalent 只读代理（原则上不涉及写）
 *
 * @author noear 2026/3/20 created
 */
public class TerminalTalentProxy implements Talent {
    private final TerminalTalent terminalTalent;
    /** 按工具名去重（edit 等会连带再加 read / write），保持首次加入的顺序 */
    private final Map<String, FunctionTool> toolMap = new LinkedHashMap<>();

    public TerminalTalentProxy(TerminalTalent terminalTalent) {
        this.terminalTalent = terminalTalent;
    }

    public boolean isEmpty() {
        return toolMap.isEmpty();
    }

    public void addTools(String... names) {
        for (FunctionTool tool : terminalTalent.getToolAry(names)) {
            toolMap.putIfAbsent(tool.name(), tool);
        }
    }

    @Override
    public String name() {
        return terminalTalent.name();
    }

    @Override
    public String description(Prompt prompt) {
        return terminalTalent.description(prompt);
    }

    @Override
    public TalentMetadata metadata() {
        return terminalTalent.metadata();
    }

    @Override
    public boolean isEnabled() {
        return terminalTalent.isEnabled();
    }

    @Override
    public void setEnabled(Boolean enabled) {
        terminalTalent.setEnabled(enabled);
    }

    @Override
    public boolean isSupported(Prompt prompt) {
        return terminalTalent.isSupported(prompt);
    }

    @Override
    public void onAttach(Prompt prompt) {
        terminalTalent.onAttach(prompt);
    }

    @Override
    public String getInstruction(Prompt prompt) {
        return terminalTalent.getInstruction(prompt);
    }

    @Override
    public Collection<FunctionTool> getTools(Prompt prompt) {
        if (terminalTalent.isBashAsyncEnabled()) {
            return toolMap.values();
        } else {
            return toolMap.values().stream()
                    .filter(t -> terminalTalent.isNotAsyncBash(t.name()))
                    .collect(Collectors.toList());
        }
    }
}