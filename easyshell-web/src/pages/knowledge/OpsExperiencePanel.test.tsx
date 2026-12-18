import { afterEach, beforeAll, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { getOpsScriptVersion, listOpsExperiences } from '../../api/aiOps';
import OpsExperiencePanel from './OpsExperiencePanel';

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string, options?: { id?: number }) => options?.id ? `${key} ${options.id}` : key }),
}));
vi.mock('../../api/aiOps', () => ({ listOpsExperiences: vi.fn(), getOpsScriptVersion: vi.fn() }));

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({
      matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {},
    }),
  });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });

it('keeps a shared version readable without an origin link and links only a valid owner incident', async () => {
  vi.mocked(listOpsExperiences).mockResolvedValue({ code: 200, message: '', data: [
    { id: 1, scope: 'HOST', title: 'Owned', incidentId: 42 },
    { id: 2, scope: 'HOST', title: 'Other host', incidentId: null },
    { id: 3, scope: 'HOST', title: 'Unavailable origin', incidentId: 0 },
    { id: 4, scope: 'GENERAL', title: 'Shared finding', scriptVersion: 17, scriptId: 8, verifiedHostIds: ['worker-1'] },
  ] });
  vi.mocked(getOpsScriptVersion).mockResolvedValue({ code: 200, message: '', data: {
    id: 17, interpreter: '/bin/sh', scriptPreview: 'printf verified',
  } });
  render(<MemoryRouter><OpsExperiencePanel /></MemoryRouter>);
  expect((await screen.findByRole('link', { name: 'aiOps.incidentTitle 42' })).getAttribute('href'))
    .toBe('/ai/ops?tab=operations&incident=42');
  expect(screen.getAllByRole('link')).toHaveLength(1);
  fireEvent.click(screen.getByRole('radio', { name: 'aiOps.scope.GENERAL' }));
  expect(screen.getByText('worker-1')).toBeTruthy();
  expect(screen.queryByRole('link', { name: /aiOps\.incidentTitle/ })).toBeNull();
  expect(screen.getByRole('link', { name: 'aiOps.libraryScript' }).getAttribute('href')).toBe('/script/edit/8');
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.scriptVersion #17' }));
  expect(await within(await screen.findByRole('dialog')).findByText('printf verified')).toBeTruthy();
  expect(getOpsScriptVersion).toHaveBeenCalledExactlyOnceWith(17);
});
