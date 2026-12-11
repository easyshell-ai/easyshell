/** Variable insertion logic, kept separate from React components for react-refresh. */

export type VariableInsertMode = 'template' | 'expression' | 'path';

/** Build inserted text without side effects. Unit tests cover all three insertion modes. */
export function formatVariableInsert(path: string, mode: VariableInsertMode): string {
  return mode === 'template' ? `\${${path}}` : path;
}

/** Generate the data-testid suffix by replacing groups of nonalphanumeric characters with hyphens. */
export function variableTestId(path: string): string {
  return `variable-picker-item-${path.replace(/[^A-Za-z0-9]+/g, '-').replace(/^-|-$/g, '')}`;
}
