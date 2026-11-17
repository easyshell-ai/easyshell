import { darkTheme, lightTheme, themeByMode } from './themeConfig';
import { DEFAULT_ACCENT } from './appearance';

/** 业务含义保持不变；颜色复用全站 token，不再维护第二套品牌/中性色。 */
export type SemanticKey =
  | 'online' | 'offline' | 'unstable' | 'pending' | 'queued' | 'running'
  | 'waiting' | 'approvalWaiting' | 'succeeded' | 'partial' | 'timeout'
  | 'compensating' | 'interrupted' | 'failed' | 'skipped' | 'cancelled'
  | 'riskLow' | 'riskMedium' | 'riskHigh' | 'riskBanned' | 'versionMismatch';
export type SemanticMode = 'dark' | 'light';
export interface SemanticColors { text: string; bg: string; border: string }

function fromToken(role: 'Success' | 'Warning' | 'Error' | 'Info' | 'Primary') {
  const colors = (token: NonNullable<typeof darkTheme.token>): SemanticColors => ({
    text: token[`color${role}Text`]!,
    bg: token[`color${role}Bg`]!,
    border: token[`color${role}Border`]!,
  });
  return { dark: colors(darkTheme.token!), light: colors(lightTheme.token!) };
}
function neutral(): Record<SemanticMode, SemanticColors> {
  const colors = (token: NonNullable<typeof darkTheme.token>): SemanticColors => ({
    text: token.colorTextSecondary!, bg: token.colorFillSecondary!, border: token.colorBorder!,
  });
  return { dark: colors(darkTheme.token!), light: colors(lightTheme.token!) };
}

const success = fromToken('Success');
const warning = fromToken('Warning');
const error = fromToken('Error');
const info = fromToken('Info');
const waiting = fromToken('Primary');
const inactive = neutral();

export const SEMANTIC: Record<SemanticKey, Record<SemanticMode, SemanticColors>> = {
  online: success, offline: error, unstable: warning, pending: inactive, queued: inactive,
  running: info, waiting, approvalWaiting: waiting, succeeded: success, partial: warning,
  timeout: warning, compensating: warning, interrupted: warning, failed: error,
  skipped: inactive, cancelled: inactive, riskLow: success, riskMedium: warning, riskHigh: error,
  // 禁止级风险的既有紫色是风险语义，而非品牌/等待态；保留区分，不改风险含义。
  riskBanned: {
    dark: { text: '#c0a8dd', bg: 'rgba(192,168,221,0.15)', border: 'rgba(192,168,221,0.30)' },
    light: { text: '#4c2889', bg: 'rgba(76,40,137,0.06)', border: 'rgba(76,40,137,0.22)' },
  },
  versionMismatch: info,
};

export const SEMANTIC_CSS_PREFIX = 'es-sem';
const kebab = (key: string): string => key.replace(/([a-z0-9])([A-Z])/g, '$1-$2').toLowerCase();
export function semanticVar(key: SemanticKey, part: keyof SemanticColors = 'text'): string {
  return `var(--${SEMANTIC_CSS_PREFIX}-${kebab(key)}-${part})`;
}
/** 唯一业务语义变量注入点；AntD 基础色由 cssVar 输出。 */
export function applySemanticColors(mode: SemanticMode, accentColor = DEFAULT_ACCENT): void {
  if (typeof document === 'undefined') return;
  const token = themeByMode(mode === 'dark', accentColor).token!;
  for (const [key, modes] of Object.entries(SEMANTIC)) {
    const colors = key === 'waiting' || key === 'approvalWaiting'
      ? { text: token.colorPrimaryText!, bg: token.colorPrimaryBg!, border: token.colorPrimaryBorder! }
      : modes[mode];
    for (const [part, color] of Object.entries(colors)) {
      document.documentElement.style.setProperty(`--${SEMANTIC_CSS_PREFIX}-${kebab(key)}-${part}`, color);
    }
  }
}
