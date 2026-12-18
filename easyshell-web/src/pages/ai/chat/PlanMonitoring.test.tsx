import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';
import translations from '../../../i18n/planMonitoring.json';
import { PlanMonitoring } from './PlanMonitoring';

const i18n = vi.hoisted(() => ({ language: 'en-US' }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ i18n }) }));
afterEach(() => {
  cleanup();
  i18n.language = 'en-US';
});

const copy = translations['en-US'];

it('distinguishes no active instances, first sample pending, partial evidence and full coverage', () => {
  const view = render(<PlanMonitoring monitoring={{ activeRules: 0, sampledRules: 0 }} />);
  expect(screen.getByText(copy.none)).toBeTruthy();
  expect(screen.getByText(copy.current).parentElement?.getAttribute('aria-atomic')).toBe('true');
  view.rerender(<PlanMonitoring monitoring={{ activeRules: 3, sampledRules: 0 }} />);
  expect(screen.getByText(copy.awaiting)).toBeTruthy();
  view.rerender(<PlanMonitoring monitoring={{ activeRules: 3, sampledRules: 2 }} />);
  expect(screen.getByText(copy.partial)).toBeTruthy();
  expect(view.container.textContent).toContain('Active rule instances: 3 · With periodic samples: 2');
  view.rerender(<PlanMonitoring monitoring={{ activeRules: 3, sampledRules: 3 }} />);
  expect(screen.getByText(copy.received)).toBeTruthy();
  expect(view.container.querySelector('button, a')).toBeNull();
  view.rerender(<PlanMonitoring monitoring={null} />);
  expect(screen.getByText(copy.unknown)).toBeTruthy();
  expect(view.container.textContent).not.toContain(copy.active);
});

it('never treats absent or inconsistent evidence as zero or successful monitoring', () => {
  const view = render(<PlanMonitoring />);
  expect(screen.getByText(copy.unknown)).toBeTruthy();
  for (const [activeRules, sampledRules] of [[0, 1], [-1, -1], [1, -1], [1.5, 1], [2, 0.1], [Infinity, 0]]) {
    view.rerender(<PlanMonitoring monitoring={{ activeRules, sampledRules }} />);
    expect(screen.getByText(copy.unknown)).toBeTruthy();
    expect(view.container.textContent).not.toContain(copy.sampled);
  }
});

it.each(SUPPORTED_LANGUAGES)('has complete scope and monitoring copy for $code', ({ code }) => {
  i18n.language = code;
  const localized = translations[code];
  expect(Object.keys(localized).sort()).toEqual(Object.keys(copy).sort());
  expect(Object.values(localized).every(value => value.trim().length > 0)).toBe(true);
  render(<PlanMonitoring monitoring={{ activeRules: 2, sampledRules: 1 }} />);
  expect(screen.getByText(localized.current)).toBeTruthy();
  expect(screen.getByText(localized.partial)).toBeTruthy();
});
