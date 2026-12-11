/**
 * Keep expression-building logic separate from the React component for react-refresh.
 *
 * Compose the left operand, operator, and right operand using existing server
 * syntax. The advanced textarea remains the source of truth.
 */

export const CONDITION_OPERATORS = ['==', '!=', '>', '<', '>=', '<=', 'contains'] as const;

export type ConditionOperator = (typeof CONDITION_OPERATORS)[number];

export interface ConditionParts {
  left: string;
  operator: ConditionOperator;
  /** Display value without enclosing quotes. Variable paths are preserved verbatim. */
  right: string;
}

const OPERATOR_PATTERN = /(==|!=|>=|<=|>|<|contains)/;
const SIMPLE_EXPRESSION = /^(\S+)\s*(==|!=|>=|<=|>|<|contains)\s*(.+)$/;
const PATH_PATTERN = /^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+$/;
const NUMBER_PATTERN = /^-?\d+(?:\.\d+)?$/;

export function isVariableLikeOperand(value: string): boolean {
  return PATH_PATTERN.test(value);
}

function unquote(value: string): string {
  if (value.length >= 2 && value.startsWith("'") && value.endsWith("'")) {
    return value.slice(1, -1).replace(/\\'/g, "'").replace(/\\\\/g, '\\');
  }
  return value;
}

function quoteLiteral(value: string): string {
  return `'${value.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;
}

/**
 * Keep variable paths, numbers, booleans, and quoted strings unchanged on the right.
 * Escape other values as server-compatible single-quoted literals.
 */
export function formatOperand(value: string): string {
  const trimmed = value.trim();
  if (!trimmed) return '';
  if (isVariableLikeOperand(trimmed)) return trimmed;
  if (NUMBER_PATTERN.test(trimmed)) return trimmed;
  if (trimmed === 'true' || trimmed === 'false' || trimmed === 'null') return trimmed;
  if (
    (trimmed.startsWith("'") && trimmed.endsWith("'")) ||
    (trimmed.startsWith('"') && trimmed.endsWith('"'))
  ) {
    return trimmed;
  }
  return quoteLiteral(trimmed);
}

/** Compose an expression. Return an empty string when either operand is absent so callers can preserve raw input. */
export function composeCondition(parts: ConditionParts): string {
  const left = parts.left.trim();
  const right = parts.right.trim();
  if (!left || !right) return '';
  return `${left} ${parts.operator} ${formatOperand(right)}`;
}

/**
 * Parse only a single supported condition, without && or ||.
 * Return null for unsupported expressions so the raw textarea retains its value.
 */
export function parseCondition(expression: string | null | undefined): ConditionParts | null {
  const text = (expression || '').trim();
  if (!text) return null;
  if (/\s(?:&&|\|\|)\s/.test(text)) return null;
  const match = SIMPLE_EXPRESSION.exec(text);
  if (!match) return null;
  const [, left, operator, rawRight] = match;
  if (!left.trim() || !rawRight.trim()) return null;
  if (OPERATOR_PATTERN.test(rawRight)) return null;
  if (!CONDITION_OPERATORS.includes(operator as ConditionOperator)) return null;
  return {
    left: left.trim(),
    operator: operator as ConditionOperator,
    right: unquote(rawRight.trim()),
  };
}

/** Detect operators unavailable in the builder so the UI can suggest advanced mode. */
export function isAdvancedCondition(expression: string | null | undefined): boolean {
  const text = (expression || '').trim();
  return !!text && parseCondition(text) === null && OPERATOR_PATTERN.test(text);
}
