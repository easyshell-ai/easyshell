import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import { ToolCallView } from './components';
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
afterEach(cleanup);
it('does not equate a result string with success', () => {
  render(<ToolCallView toolName="tool" toolArgs="{}" toolResult="error: failed" />);
  expect(screen.getByText('components.toolCall.received')).toBeTruthy();
  expect(document.querySelector('.anticon-check-circle')).toBeNull();
});
it('shows no-result for historical incomplete tool calls instead of a spinner', () => {
  render(<ToolCallView toolName="tool" toolArgs="{}" />);
  expect(screen.getByText('components.toolCall.noResult')).toBeTruthy();
  expect(document.querySelector('.anticon-spin')).toBeNull();
});
