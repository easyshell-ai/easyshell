import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, beforeAll, expect, it } from 'vitest';
import MessageTargetRefs from './MessageTargetRefs';
import type { ChatTargetRef } from '../../types';
import '../../i18n';
import { i18nReady } from '../../i18n';

afterEach(cleanup);
beforeAll(async () => { await i18nReady; });
const ref: ChatTargetRef = { type: 'HOST', id: 'retired-host', name: 'Old host name', generation: 7,
  sourceClusterId: '42', sourceClusterName: 'Old cluster', membershipRevision: 11 };

it('displays captured identity and provenance even for retired resources, without execution actions', () => {
  render(<MessageTargetRefs refs={[ref]} />);
  const item = screen.getByRole('listitem', { hidden: true });
  expect(item.textContent).toContain('Old host name');
  expect(item.textContent).toContain('retired-host');
  expect(item.textContent).toContain('7');
  expect(item.textContent).toContain('Old cluster');
  expect(item.textContent).toContain('42');
  expect(item.textContent).toContain('11');
  expect(screen.queryByRole('button')).toBeNull();
  expect(screen.queryByRole('link')).toBeNull();
});

it('does not invent refs for old messages', () => {
  const view = render(<MessageTargetRefs />);
  expect(view.container.innerHTML).toBe('');
  view.rerender(<MessageTargetRefs refs={[]} />);
  expect(view.container.querySelector('summary')).not.toBeNull();
  expect(screen.queryByRole('listitem')).toBeNull();
});

it('uses captured ids when names are unavailable and masks secret-like labels', () => {
  const view = render(<MessageTargetRefs refs={[{ ...ref, name: null, sourceClusterName: null }]} />);
  expect(view.container.textContent).toContain('retired-host');
  expect(view.container.textContent).toContain('42');
  view.rerender(<MessageTargetRefs refs={[{ ...ref, name: 'password=label-secret' }]} />);
  expect(view.container.innerHTML).not.toContain('label-secret');
});
