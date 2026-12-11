/**
 * Redact workflow drafts before storing them in localStorage (§4.3, B2 #16).
 *
 * Mirror the Java SensitiveDataFilter patterns. Although M1 has no secret input type,
 * users can paste credentials into script or parameters in drafts stored as
 * wf-draft-{id}. Unit tests check parity with the Java filter.
 */

const MASK = '***';

interface Rule {
  name: string;
  pattern: RegExp;
  replace: (groups: RegExpMatchArray) => string;
}

const RULES: Rule[] = [
  {
    name: 'key-value',
    // password=xxx / passwd:xxx / pwd=xxx / secret / token / api_key / access-key / auth_token
    pattern: /(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|auth[_-]?token)\s*[=:]\s*['"]?([^\s'"&;,}{\]]+)/gi,
    replace: (g) => `${g[1]}=${MASK}`,
  },
  {
    name: 'bearer',
    pattern: /(Bearer)\s+([A-Za-z0-9\-._~+/]+=*)/g,
    replace: (g) => `${g[1]} ${MASK}`,
  },
  {
    name: 'openai-key',
    pattern: /(sk-[A-Za-z0-9]{20,})/g,
    replace: () => `sk-${MASK}`,
  },
  {
    name: 'aws-key',
    pattern: /(AKIA[A-Z0-9]{16})/g,
    replace: () => `AKIA${MASK}`,
  },
  {
    name: 'private-key',
    pattern: /-----BEGIN\s+(RSA\s+)?PRIVATE\s+KEY-----[\s\S]*?-----END\s+(RSA\s+)?PRIVATE\s+KEY-----/g,
    replace: () => `-----BEGIN PRIVATE KEY-----\n${MASK}\n-----END PRIVATE KEY-----`,
  },
  {
    name: 'connection-string',
    pattern: /(mysql|postgresql|postgres|jdbc):\/\/[^:]+:([^@\s]+)@/gi,
    replace: (g) => {
      const full = g[0];
      const colonIdx = full.indexOf('://');
      if (colonIdx < 0) return full;
      const prefix = full.slice(0, colonIdx + 3);
      const rest = full.slice(colonIdx + 3);
      const userColonIdx = rest.indexOf(':');
      const atIdx = rest.indexOf('@');
      if (userColonIdx >= 0 && atIdx > userColonIdx) {
        return `${prefix}${rest.slice(0, userColonIdx + 1)}${MASK}@`;
      }
      return full;
    },
  },
  {
    name: 'long-token',
    pattern: /(api[_-]?key|secret[_-]?key|private[_-]?key)\s*[=:]\s*['"]?([A-Za-z0-9+/=]{32,})/gi,
    replace: (g) => `${g[1]}=${MASK}`,
  },
  {
    name: 'export-env',
    pattern: /export\s+(\w*(PASSWORD|SECRET|TOKEN|KEY|CREDENTIAL)\w*)\s*=\s*['"]?([^\s'"]+)/gi,
    replace: (g) => `export ${g[1]}=${MASK}`,
  },
];

/** Apply each redaction rule globally in order, matching the Java filter(). */
export function filterSensitive(text: string): string {
  if (!text) return text;
  let filtered = text;
  for (const rule of RULES) {
    filtered = filtered.replace(rule.pattern, (...args: unknown[]) => {
      // The replace callback ends with offset and source string. Remove those two arguments to keep only capture groups.
      const groups = args.slice(0, -2) as unknown as RegExpMatchArray;
      return rule.replace(groups);
    });
  }
  return filtered;
}

/** Serialize the whole definition and redact recognized credentials before persisting it. */
export function sanitizeDefinitionForStorage(definition: unknown): string {
  return filterSensitive(JSON.stringify(definition));
}

export const SENSITIVE_RULE_NAMES = RULES.map((r) => r.name);
