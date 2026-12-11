package com.easyshell.server.workflow.model;

/**
 * Character range of a parameter value in the rendered script. L3 checks only these ranges,
 * leaving expressions already present in the user's script unchanged (§2.4.7).
 *
 * @param start inclusive start of the range
 * @param end exclusive end of the range
 * @param raw whether the parameter used raw-value rendering
 */
public record ValueRange(int start, int end, boolean raw) {
}
