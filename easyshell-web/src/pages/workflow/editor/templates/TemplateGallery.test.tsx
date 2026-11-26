import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { TemplateGallery } from './TemplateGallery';
import { templateById } from './index';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options), i18n: { language: 'en-US', resolvedLanguage: 'en-US' } }) };
});

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: (query: string) => ({
      matches: false, media: query, onchange: null,
      addListener: () => {}, removeListener: () => {},
      addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
    }),
  });
});

afterEach(cleanup);

describe('TemplateGallery', () => {
  it('identifies the real AI call and its prerequisites without changing existing labels', () => {
    const onApply = vi.fn();
    const definition = templateById('aiReview')!.build();
    render(<TemplateGallery open definition={{ ...definition, nodes: [] }} onCancel={vi.fn()} onApply={onApply} />);

    const aiCard = screen.getByTestId('workflow-template-aiReview').closest('.ant-card') as HTMLElement;
    expect(within(aiCard).getByText('Real external AI call')).toBeTruthy();
    expect(aiCard.textContent).toContain('Configure the default AI provider and model before running');
    expect(aiCard.textContent).toContain('Input is sent to the configured external AI model; enter only non-sensitive information');
    expect(aiCard.textContent).not.toContain('Simulated data');
    expect(aiCard.textContent).not.toContain('Real side effects');

    for (const id of ['disk', 'health']) {
      const card = screen.getByTestId(`workflow-template-${id}`).closest('.ant-card') as HTMLElement;
      expect(card.textContent).toContain('Simulated data');
    }
    const restart = screen.getByTestId('workflow-template-restart').closest('.ant-card') as HTMLElement;
    expect(restart.textContent).toContain('Real side effects');
    expect(restart.textContent).toContain('This template can restart a real service');

    fireEvent.click(screen.getByTestId('workflow-template-aiReview'));
    expect(onApply).toHaveBeenCalledWith(definition, 'aiReview');
  });
});
