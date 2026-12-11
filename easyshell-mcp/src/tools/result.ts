import { toMcpError } from "../errors.js";

export const readOnlyHints = { readOnlyHint: true, idempotentHint: true, openWorldHint: false };

export async function toolResult(request: Promise<unknown>) {
  try {
    const data = await request;
    return { content: [{ type: "text" as const, text: JSON.stringify(data, null, 2) ?? "null" }] };
  } catch (error) {
    return toMcpError(error);
  }
}

export function apiQuery(values: Record<string, string | number | boolean | undefined>): Record<string, string> {
  const params: Record<string, string> = {};
  for (const [key, value] of Object.entries(values)) {
    if (value !== undefined) params[key] = String(value);
  }
  return params;
}

/** Return only the named fields from a backend object. */
export function pickFields(value: unknown, fields: readonly string[]): Record<string, unknown> {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return {};
  const record = value as Record<string, unknown>;
  return Object.fromEntries(fields.filter(field => Object.hasOwn(record, field)).map(field => [field, record[field]]));
}
