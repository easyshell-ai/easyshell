package com.easyshell.server.workflow.model;

/**
 * L2 rendering result: complete rendered script and character spans contributed by parameter values (§2.4.4, N2).
 *
 * @param rendered full rendered script
 * @param valueRanges character ranges in rendered for each {{NAME}} replacement, in occurrence order and covering only the substituted value
 */
public record RenderResult(String rendered, java.util.List<ValueRange> valueRanges) {

    public RenderResult {
        valueRanges = valueRanges == null ? java.util.List.of() : java.util.List.copyOf(valueRanges);
    }
}
