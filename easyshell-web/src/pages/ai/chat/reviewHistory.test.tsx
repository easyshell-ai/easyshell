import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';
import translations from '../../../i18n/reviewHistory.json';
import { ThinkingLog } from './components';
import ProcessModal from './ProcessModal';

const i18n = vi.hoisted(() => ({ language: 'en-US' }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ i18n, t: (key: string) => key }) }));
afterEach(() => {
  cleanup();
  i18n.language = 'en-US';
});

const copy = translations['en-US'];

it('gives empty, multilingual and contradictory entries the same neutral status', () => {
  const { container } = render(<ThinkingLog messages={[
    '[[review_start]]', '[[review_complete]]', '[[review_complete]] 未通过 · 失敗 · aprobado',
    '[[review_complete]] PASS FAIL PARTIAL', '[[review_complete]] PASS', '[[review_complete]] FAIL',
  ]} />);
  const labels = screen.getAllByText(copy.unknown);
  expect(labels).toHaveLength(6);
  expect(new Set(labels.map(label => getComputedStyle(label).color)).size).toBe(1);
  expect(screen.getByText('未通过 · 失敗 · aprobado')).toBeTruthy();
  expect(screen.getByText('PASS FAIL PARTIAL')).toBeTruthy();
  expect(container.querySelector('.anticon-check-circle, .anticon-close-circle, .anticon-exclamation-circle')).toBeNull();
});

it('preserves ordinary prose and renders historical review content as masked, inert text', () => {
  const thinkingLog = ['Review complete PASS', '[[review_start]] password=private',
    '[[review_complete]] Review complete FAIL <b>PASS</b> token=private'];
  render(<ProcessModal visible onClose={vi.fn()} processData={{ plan: null, toolCalls: [], thinkingLog }} />);
  expect(screen.getAllByText(copy.unknown)).toHaveLength(2);
  expect(screen.getByText('Review complete PASS')).toBeTruthy();
  expect(screen.getByText('password=***')).toBeTruthy();
  expect(screen.getByText('Review complete FAIL <b>PASS</b> token=***')).toBeTruthy();
  expect(document.body.textContent).not.toMatch(/private|\[\[review_/);
});

it('localizes phase and unknown outcome on language changes without translating the recorded text', () => {
  const messages = ['[[review_start]]', '[[review_complete]] PASS token=private'];
  const view = render(<ThinkingLog messages={messages} />);
  for (const { code } of SUPPORTED_LANGUAGES) {
    i18n.language = code;
    view.rerender(<ThinkingLog messages={messages} />);
    const localized = translations[code];
    expect(screen.getByText(localized.started)).toBeTruthy();
    expect(screen.getByText(localized.completed)).toBeTruthy();
    expect(screen.getAllByText(localized.unknown)).toHaveLength(2);
    expect(screen.getByText('PASS token=***')).toBeTruthy();
    expect(view.container.textContent).not.toContain('private');
  }
});
