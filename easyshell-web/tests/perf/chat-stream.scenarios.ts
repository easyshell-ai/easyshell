import type { AgentEvent, AiChatMessage, AiChatSegment } from '../../src/types';

export const sessionId = 'chat-perf-session';
export const runId = 'chat-perf-run';
export const prompt = 'Synthetic chat benchmark turn';
export const persistedAt = '2025-01-02T04:00:02Z';
export const cadenceMs = 20;

export const scenarios = [
  { name: 'smoke', historyRows: 2, contentFrames: 12, firstContentDelayMs: 0, rich: false, checkpoint: 3 },
  { name: 'short', historyRows: 2, contentFrames: 120, firstContentDelayMs: 1200, rich: false },
  { name: 'long', historyRows: 100, contentFrames: 2000, firstContentDelayMs: 1200, rich: true },
] as const;

export type Scenario = (typeof scenarios)[number];
export type Frame = { sequence: number; event: AgentEvent; contentIndex?: number };
export type Block = { tag: string; text: string };

export function marker(index: number) {
  return `P${String(index).padStart(4, '0')}Z`;
}

export function buildHistory(count: number): AiChatMessage[] {
  return Array.from({ length: count }, (_, i) => ({
    id: i + 1,
    sessionId,
    role: i % 2 === 0 ? 'user' : 'assistant',
    content: `Synthetic history row ${i + 1}`,
    createdAt: new Date(Date.UTC(2025, 0, 1, 0, 0, i)).toISOString(),
  }));
}

export function buildFixture(scenario: Scenario) {
  const history = buildHistory(scenario.historyRows);
  const assistantId = history.length + 2;
  const frames: Frame[] = [];
  const push = (event: AgentEvent, contentIndex?: number) => {
    frames.push({ sequence: frames.length + 1, event, contentIndex });
  };
  const segments: AiChatSegment[] = [];
  const blocks: Block[] = [];
  let raw = '';
  let plain = '';
  let code = '';
  const tableStart = 301;
  const codeStart = 551;
  const boundaries = scenario.rich ? [tableStart, codeStart] : [];

  push({ type: 'ITERATION_START', iteration: 1, maxIterations: 1 });
  for (let i = 1; i <= scenario.contentFrames; i++) {
    if (boundaries.includes(i)) {
      const toolName = i === tableStart ? 'sampleTable' : 'sampleFence';
      const callId = `fixture-${toolName}`;
      push({ type: 'TOOL_CALL', callId, toolName, toolArgs: '{}' });
      push({ type: 'TOOL_RESULT', callId, toolName, toolResult: 'Synthetic result' });
      segments.push({ kind: 'tool', toolCallId: callId, toolName, toolArgs: '{}', toolResult: 'Synthetic result' });
    }
    const line = `样本 ${marker(i)}`;
    let content: string;
    if (scenario.rich && i === scenario.contentFrames) {
      content = `\`\`\`\n\n${line}`;
      blocks.push({ tag: 'code', text: code }, { tag: 'p', text: line });
    } else if (scenario.rich && i >= codeStart) {
      const comment = `// ${line}\n`;
      code += comment;
      content = (i === codeStart ? '\n\n```js\n' : '') + comment;
    } else if (scenario.rich && i >= tableStart) {
      const start = i === tableStart;
      content = (start ? '\n\n| 类型 | 标记 |\n| --- | --- |\n' : '') + `| 合成 | ${line} |\n`;
      if (start) blocks.push({ tag: 'th', text: '类型' }, { tag: 'th', text: '标记' });
      blocks.push({ tag: 'td', text: '合成' }, { tag: 'td', text: line });
    } else {
      content = `${i === 1 ? '' : ' '}${line}`;
      plain += content;
      if (i === (scenario.rich ? tableStart - 1 : scenario.contentFrames)) blocks.push({ tag: 'p', text: plain });
    }
    const last = segments.at(-1);
    if (last?.kind === 'text') last.text += content;
    else segments.push({ kind: 'text', text: content });
    raw += content;
    push({ type: 'CONTENT', content }, i);
  }
  push({ type: 'DONE' });

  const userMessage: AiChatMessage = {
    id: assistantId - 1, sessionId, role: 'user', content: prompt, createdAt: '2025-01-02T04:00:01Z',
  };
  const assistantMessage: AiChatMessage = {
    id: assistantId, sessionId, role: 'assistant', content: raw, segments, createdAt: persistedAt,
  };
  return { history, userMessage, assistantMessage, frames, blocks, boundaries };
}
