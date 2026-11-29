import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';

vi.mock('../api', () => ({ getWorkflowRun: vi.fn(), getWorkflowVersion: vi.fn(), cancelWorkflowRun: vi.fn(), testRunNode: vi.fn() }));
const canvas = vi.hoisted(() => ({ props: undefined as Record<string, unknown> | undefined }));
vi.mock('../editor/canvas/WorkflowCanvas', () => ({
  default: (props: Record<string, unknown>) => {
    canvas.props = props;
    return <button type="button" data-testid="canvas-node-n1" onClick={() => (props.onNodeClick as (payload: { nodeRunId: string; nodeKey: string }) => void)({ nodeRunId: 'nr-1b', nodeKey: 'n1' })}>n1 canvas node</button>;
  },
}));
vi.mock('./RunLogPanel', () => ({ default: () => <div /> }));
vi.mock('react-i18next', () => { const t = (key: string) => key; return { useTranslation: () => ({ t }) }; });

import { getWorkflowRun, getWorkflowVersion } from '../api';
import Monitor from './monitor';

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  window.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });

describe('run detail provenance', () => {
  it('clears previously visible snapshots when refresh is forbidden', async () => {
    vi.mocked(getWorkflowRun).mockResolvedValueOnce({ code: 200, data: { run: { id: 'r1', workflowId: 1, versionId: 2, versionNo: 1, status: 'succeeded', triggerType: 'manual', input: { secret: 'old-sensitive-value' } }, nodeRuns: [] } } as never)
      .mockResolvedValueOnce({ code: 403 } as never);
    vi.mocked(getWorkflowVersion).mockResolvedValue({ code: 403 } as never);
    render(<MemoryRouter initialEntries={['/workflow/run/r1']}><Routes><Route path="/workflow/run/:runId" element={<Monitor />} /></Routes></MemoryRouter>);
    expect(await screen.findByText(/old-sensitive-value/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /common.refresh/ }));
    await waitFor(() => expect(screen.getByText('workflow.error.403')).toBeTruthy());
    expect(screen.queryByText(/old-sensitive-value/)).toBeNull();
  });

  it('opens the same inspector from a canvas node and keeps table parity after switching', async () => {
    vi.mocked(getWorkflowRun).mockResolvedValue({ code: 200, data: {
      run: { id: 'r1', workflowId: 1, versionId: 2, versionNo: 1, status: 'succeeded', triggerType: 'manual', input: null },
      nodeRuns: [
        { id: 'nr-1a', runId: 'r1', nodeKey: 'n1', nodeType: 'script-exec', attempt: 1, status: 'failed', input: null, output: { value: 'old-attempt' }, createdAt: '' },
        { id: 'nr-1b', runId: 'r1', nodeKey: 'n1', nodeType: 'script-exec', attempt: 2, status: 'succeeded', input: null, output: { value: 'canvas-output' }, createdAt: '' },
        { id: 'nr-2', runId: 'r1', nodeKey: 'n2', nodeType: 'condition', attempt: 1, status: 'succeeded', input: null, output: { result: true }, createdAt: '' },
      ],
    } } as never);
    vi.mocked(getWorkflowVersion).mockResolvedValue({ code: 200, data: { definition: {
      nodes: [{ key: 'n1', type: 'script-exec', name: 'N1', config: {} }, { key: 'n2', type: 'condition', name: 'N2', config: {} }], edges: [], variables: {},
    } } } as never);

    render(<MemoryRouter initialEntries={['/workflow/run/r1']}><Routes><Route path="/workflow/run/:runId" element={<Monitor />} /></Routes></MemoryRouter>);
    await screen.findByText(/workflow.run.title/);

    fireEvent.click(await screen.findByTestId('canvas-node-n1'));
    expect((await screen.findByTestId('run-node-inspector')).textContent).toContain('canvas-output');
    expect(screen.getByTestId('run-node-inspector').textContent).toContain('n1');
    expect(screen.getByTestId('run-node-inspector').textContent).not.toContain('old-attempt');

    const n2Row = screen.getByText('n2').closest('tr');
    expect(n2Row).not.toBeNull();
    fireEvent.click(n2Row!);
    expect((await screen.findByTestId('run-node-inspector')).textContent).toContain('"result": true');
    expect(screen.getByTestId('run-node-inspector').textContent).toContain('n2');

    fireEvent.click(screen.getByRole('button', { name: /common.refresh/ }));
    await waitFor(() => expect(getWorkflowRun).toHaveBeenCalledTimes(2));
    expect((await screen.findByTestId('run-node-inspector')).textContent).toContain('n2');

    const n1Rows = screen.getAllByText('n1').map((cell) => cell.closest('tr')).filter(Boolean);
    fireEvent.click(n1Rows[0]!);
    expect((await screen.findByTestId('run-node-inspector')).textContent).toContain('old-attempt');
    fireEvent.click(n1Rows[1]!);
    expect((await screen.findByTestId('run-node-inspector')).textContent).toContain('canvas-output');
  });

  it('closes the inspector when refresh no longer returns the inspected node run', async () => {
    vi.mocked(getWorkflowRun)
      .mockResolvedValueOnce({ code: 200, data: {
        run: { id: 'r1', workflowId: 1, versionId: 2, versionNo: 1, status: 'succeeded', triggerType: 'manual', input: null },
        nodeRuns: [{ id: 'nr-1', runId: 'r1', nodeKey: 'n1', nodeType: 'wait', attempt: 1, status: 'succeeded', input: null, output: { value: 'stale' }, createdAt: '' }],
      } } as never)
      .mockResolvedValueOnce({ code: 200, data: {
        run: { id: 'r1', workflowId: 1, versionId: 2, versionNo: 1, status: 'succeeded', triggerType: 'manual', input: null },
        nodeRuns: [],
      } } as never);
    vi.mocked(getWorkflowVersion).mockResolvedValue({ code: 200, data: { definition: {
      nodes: [{ key: 'n1', type: 'wait', name: 'N1', config: {} }], edges: [], variables: {},
    } } } as never);

    render(<MemoryRouter initialEntries={['/workflow/run/r1']}><Routes><Route path="/workflow/run/:runId" element={<Monitor />} /></Routes></MemoryRouter>);
    await screen.findByText(/workflow.run.title/);
    fireEvent.click(screen.getByText('n1').closest('tr')!);
    expect(await screen.findByTestId('run-node-inspector')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /common.refresh/ }));
    await waitFor(() => expect(getWorkflowRun).toHaveBeenCalledTimes(2));
    await waitFor(() => expect(screen.queryByTestId('run-node-inspector')).toBeNull());
  });
});
