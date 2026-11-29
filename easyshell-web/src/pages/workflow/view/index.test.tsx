import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useNavigate } from 'react-router-dom';
import { getWorkflowVersion } from '../api';
import Viewer from './index';

const canvas = vi.hoisted(() => ({ props: undefined as Record<string, unknown> | undefined }));
vi.mock('../api', () => ({ getWorkflowVersion: vi.fn() }));
vi.mock('../editor/canvas/WorkflowCanvas', () => ({ default: (props: Record<string, unknown>) => {
  canvas.props = props;
  return <div data-testid="readonly-canvas" />;
} }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
const digest = 'a'.repeat(64);
const version = { id: 34, version: 0, baseVersion: 2, definitionSha256: digest, isValid: true, createdAt: '',
  definition: { schemaVersion: 1, defaultOnUpstreamFailure: 'abort', onRejection: 'abort', variables: {}, nodes: [], edges: [] } };
function show(path = '/workflow/view/12/versions/34') {
  return render(<MemoryRouter initialEntries={[path]}><Routes>
    <Route path="/workflow/view/:id/versions/:versionId" element={<Viewer />} />
  </Routes></MemoryRouter>);
}
beforeEach(() => {
  canvas.props = undefined;
  vi.mocked(getWorkflowVersion).mockResolvedValue({ code: 200, data: version } as never);
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });

it('reads the exact version with matching expectations and supplies only a read-only canvas', async () => {
  show(`/workflow/view/12/versions/34?expectDigest=${digest}&expectBaseVersion=2`);
  await screen.findByTestId('readonly-canvas');
  expect(getWorkflowVersion).toHaveBeenCalledWith(12, 34);
  expect(canvas.props?.readOnly).toBe(true);
  expect(screen.queryByText('workflowVersionViewer.changed')).toBeNull();
  expect(screen.queryByRole('button')).toBeNull();
});
it.each([`expectDigest=${'b'.repeat(64)}`, 'expectBaseVersion=1'])('reports changed content for %s', async query => {
  show(`/workflow/view/12/versions/34?${query}`);
  expect(await screen.findByText('workflowVersionViewer.changed')).toBeTruthy();
  expect(screen.getByTestId('readonly-canvas')).toBeTruthy();
});
it.each(['/workflow/view/01/versions/34', '/workflow/view/12/versions/0',
  '/workflow/view/12/versions/34?expectDigest=bad', '/workflow/view/12/versions/34?expectBaseVersion=-1',
  '/workflow/view/12/versions/34?expectBaseVersion=1&expectBaseVersion=2'])('rejects malformed references before reading: %s', path => {
  show(path);
  expect(screen.getByText('workflowVersionViewer.invalidReference')).toBeTruthy();
  expect(getWorkflowVersion).not.toHaveBeenCalled();
});
it.each([[403, 'forbidden'], [404, 'notFound'], [500, 'unavailable']])('shows error %s without a canvas', async (code, label) => {
  vi.mocked(getWorkflowVersion).mockResolvedValue({ code } as never);
  show();
  expect(await screen.findByText(`workflowVersionViewer.${label}`)).toBeTruthy();
  expect(screen.queryByTestId('readonly-canvas')).toBeNull();
});
it('rejects a response for the wrong version', async () => {
  vi.mocked(getWorkflowVersion).mockResolvedValue({ code: 200, data: { ...version, id: 99 } } as never);
  show();
  expect(await screen.findByText('workflowVersionViewer.unavailable')).toBeTruthy();
});

it('ignores an old response after navigating to a different workflow version', async () => {
  let resolveOld!: (value: Awaited<ReturnType<typeof getWorkflowVersion>>) => void;
  vi.mocked(getWorkflowVersion).mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve; }))
    .mockResolvedValueOnce({ code: 404 } as never);
  function Switcher() {
    const navigate = useNavigate();
    return <><button onClick={() => navigate('/workflow/view/13/versions/35')}>switch version</button><Viewer /></>;
  }
  render(<MemoryRouter initialEntries={['/workflow/view/12/versions/34']}><Routes>
    <Route path="/workflow/view/:id/versions/:versionId" element={<Switcher />} />
  </Routes></MemoryRouter>);
  fireEvent.click(screen.getByRole('button', { name: 'switch version' }));
  await screen.findByText('workflowVersionViewer.notFound');
  await act(async () => { resolveOld({ code: 200, data: version } as never); });
  expect(screen.getByText('workflowVersionViewer.notFound')).toBeTruthy();
  expect(screen.queryByTestId('readonly-canvas')).toBeNull();
});
