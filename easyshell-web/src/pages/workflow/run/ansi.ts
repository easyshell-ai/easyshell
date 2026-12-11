/**
 * Parse ANSI escapes into styled text segments for React.
 *
 * Agent logs carry SGR color and emphasis sequences. Interpret only \x1b[...m and discard other CSI sequences.
 * React renders the styled segments as spans without interpreting the log text as HTML.
 */

export interface AnsiStyle {
  color?: string;
  background?: string;
  bold?: boolean;
  dim?: boolean;
  italic?: boolean;
  underline?: boolean;
  inverse?: boolean;
}

export interface AnsiSegment {
  text: string;
  style: AnsiStyle;
}

// eslint-disable-next-line no-control-regex -- ANSI escapes begin with the ESC character (0x1b).
const ANSI_PATTERN = /\x1b\[([0-9;?]*)([A-Za-z])/g;

/** Map SGR codes 30-37 and 90-97 to the 16 standard foreground colors. */
const FOREGROUND: Record<number, string> = {
  30: '#000000', 31: '#cd3131', 32: '#0dbc79', 33: '#e5e510',
  34: '#2472c8', 35: '#bc3fbc', 36: '#11a8cd', 37: '#e5e5e5',
  90: '#666666', 91: '#f14c4c', 92: '#23d18b', 93: '#f5f543',
  94: '#3b8eea', 95: '#d670d6', 96: '#29b8db', 97: '#ffffff',
};

const BACKGROUND: Record<number, string> = {
  40: '#000000', 41: '#cd3131', 42: '#0dbc79', 43: '#e5e510',
  44: '#2472c8', 45: '#bc3fbc', 46: '#11a8cd', 47: '#e5e5e5',
  100: '#666666', 101: '#f14c4c', 102: '#23d18b', 103: '#f5f543',
  104: '#3b8eea', 105: '#d670d6', 106: '#29b8db', 107: '#ffffff',
};

/** Parse one log line into styled segments, or a single segment if it has no escapes. */
export function parseAnsi(line: string): AnsiSegment[] {
  if (!line) return [];
  const segments: AnsiSegment[] = [];
  let style: AnsiStyle = {};
  let cursor = 0;

  const push = (text: string) => {
    if (!text) return;
    const previous = segments[segments.length - 1];
    if (previous && sameStyle(previous.style, style)) {
      previous.text += text;
      return;
    }
    segments.push({ text, style: { ...style } });
  };

  ANSI_PATTERN.lastIndex = 0;
  let match: RegExpExecArray | null;
  while ((match = ANSI_PATTERN.exec(line)) !== null) {
    const [raw, params, final] = match;
    push(line.slice(cursor, match.index));
    cursor = match.index + raw.length;
    if (final === 'm') {
      style = applySgr(style, params);
    }
    // Discard cursor movement, screen clearing, and other CSI control sequences in read-only logs.
  }
  push(line.slice(cursor));
  return segments;
}

function applySgr(style: AnsiStyle, params: string): AnsiStyle {
  const codes = params
    .split(';')
    .map((part) => Number.parseInt(part, 10))
    .filter((code) => !Number.isNaN(code));
  const next: AnsiStyle = { ...style };
  if (codes.length === 0) return {};
  for (const code of codes) {
    if (code === 0) return {};
    if (code === 1) next.bold = true;
    else if (code === 2) next.dim = true;
    else if (code === 3) next.italic = true;
    else if (code === 4) next.underline = true;
    else if (code === 7) next.inverse = true;
    else if (code === 22) { next.bold = false; next.dim = false; }
    else if (code === 23) next.italic = false;
    else if (code === 24) next.underline = false;
    else if (code === 27) next.inverse = false;
    else if (code === 39) next.color = undefined;
    else if (code === 49) next.background = undefined;
    else if (FOREGROUND[code]) next.color = FOREGROUND[code];
    else if (BACKGROUND[code]) next.background = BACKGROUND[code];
  }
  return next;
}

function sameStyle(a: AnsiStyle, b: AnsiStyle): boolean {
  return (
    a.color === b.color &&
    a.background === b.background &&
    a.bold === b.bold &&
    a.dim === b.dim &&
    a.italic === b.italic &&
    a.underline === b.underline &&
    a.inverse === b.inverse
  );
}

/** Strip ANSI escapes for copying and searching. */
export function stripAnsi(line: string): string {
  return line.replace(ANSI_PATTERN, '');
}
