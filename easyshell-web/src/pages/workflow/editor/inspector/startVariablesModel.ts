/** Data-only Start input model, kept separate from components for react-refresh. */

import { NODE_KEY_PATTERN } from '../../graph';
import type { VariableSpec, VariableValueType } from '../../types';

export interface StartVariableRow {
  name: string;
  /** Display label in the run dialog. Fall back to the input name. */
  label: string;
  type: VariableValueType;
  required: boolean;
  /** Choices for string inputs only. */
  options: string[];
  default?: unknown;
  description: string;
}

/** Keep nonempty, distinct options in first-occurrence order. */
export function normalizeOptions(options: string[] | undefined): string[] {
  const seen = new Set<string>();
  const result: string[] = [];
  for (const option of options || []) {
    const trimmed = option.trim();
    if (!trimmed || seen.has(trimmed)) continue;
    seen.add(trimmed);
    result.push(trimmed);
  }
  return result;
}

export function variablesToRows(variables: Record<string, VariableSpec> | undefined): StartVariableRow[] {
  return Object.entries(variables || {}).map(([name, spec]) => ({
    name,
    label: spec?.label || '',
    type: spec?.type || 'string',
    required: !!spec?.required,
    options: normalizeOptions(spec?.options),
    default: spec?.default,
    description: spec?.description || '',
  }));
}

/** Convert rows to definition.variables, skipping invalid or duplicate names. invalidVariableNames prevents saving those rows. */
export function rowsToVariables(rows: StartVariableRow[]): Record<string, VariableSpec> {
  const result: Record<string, VariableSpec> = {};
  const seen = new Set<string>();
  for (const row of rows) {
    const name = row.name.trim();
    if (!name || !NODE_KEY_PATTERN.test(name) || seen.has(name)) continue;
    seen.add(name);
    const spec: VariableSpec = { type: row.type };
    if (row.label?.trim()) spec.label = row.label.trim();
    if (row.required) spec.required = true;
    if (row.default !== undefined && row.default !== null && row.default !== '') spec.default = row.default;
    if (row.type === 'string') {
      const options = normalizeOptions(row.options);
      if (options.length > 0) spec.options = options;
    }
    if (row.description.trim()) spec.description = row.description.trim();
    result[name] = spec;
  }
  return result;
}

export function invalidVariableNames(rows: StartVariableRow[]): string[] {
  const seen = new Set<string>();
  const invalid: string[] = [];
  for (const row of rows) {
    const name = row.name.trim();
    if (!name) continue;
    if (!NODE_KEY_PATTERN.test(name) || seen.has(name)) invalid.push(name);
    seen.add(name);
  }
  return [...new Set(invalid)];
}
