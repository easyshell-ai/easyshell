/** Accept only bare HTTP(S) service origins; never echo credentials, query strings or paths. */
export function agentServiceOrigin(value: string | null | undefined): string | undefined {
  if (!value || !/^https?:\/\/[^/?#@\\\s]+\/?$/i.test(value)) return undefined;
  try {
    return new URL(value).origin;
  } catch {
    return undefined;
  }
}
