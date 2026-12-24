import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { renderWorkflow as render } from './renderWorkflow';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { ConfigProvider } from 'antd';
import i18next from 'i18next';
import { initReactI18next } from 'react-i18next';
import enUS from '../../i18n/locales/en-US.json';

vi.mock('./api', () => ({
  getWorkflowPage: vi.fn(), getWorkflowDetail: vi.fn(), getWorkflowVersion: vi.fn(),
  triggerWorkflowRun: vi.fn(), archiveWorkflow: vi.fn(), createWorkflow: vi.fn(),
  publishWorkflow: vi.fn(), saveWorkflowDraft: vi.fn(), validateWorkflow: vi.fn(), issuesOf: () => [],
}));

import WorkflowListPage from './index';
import { createWorkflow, getWorkflowDetail, getWorkflowPage, publishWorkflow, saveWorkflowDraft, validateWorkflow } from './api';
import { templateById } from './editor/templates';

i18next.use(initReactI18next).init({ resources: { 'en-US': { translation: enUS } }, lng: 'en-US', interpolation: { escapeValue: false } });

const workflows = [1, 2].map((id) => ({ id, name: `Workflow ${id}`, status: 'draft', visibility: 'private', runCount: 0, successCount: 0, createdAt: '' }));
const detail = (id: number) => ({ code: 200, data: { draft: { id: id * 10, baseVersion: id, definitionSha256: `sha-${id}`, definition: { nodes: [], edges: [] } } } });
const deferred = () => {
  let resolve!: (value: never) => void;
  const promise = new Promise<never>((done) => { resolve = done; });
  return { promise, resolve };
};

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: (media: string) => ({ matches: false, media, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent: () => false }) });
  (window as unknown as { ResizeObserver: unknown }).ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getWorkflowPage).mockResolvedValue({ code: 200, data: { content: workflows, totalElements: 2, totalPages: 1, size: 20, number: 0 } } as never);
  vi.mocked(validateWorkflow).mockResolvedValue({ code: 200, data: { valid: true, issues: [] } } as never);
  vi.mocked(publishWorkflow).mockResolvedValue({ code: 200 } as never);
});
afterEach(cleanup);

const publishButton = async (name: string) => {
  const row = screen.getByText(name).closest('tr')!;
  fireEvent.click(within(row).getByRole('button', { name: i18next.t('common.actions') }));
  await new Promise(resolve => setTimeout(resolve, 80));
  const menus = Array.from(document.querySelectorAll('.ant-dropdown:not(.ant-dropdown-hidden) .ant-dropdown-menu'));
  const item = Array.from((menus.at(-1) || document).querySelectorAll('.ant-dropdown-menu-item'))
    .find(el => el.textContent === i18next.t('workflow.publish.action'));
  if (!item) throw new Error('publish menu item missing');
  return item as HTMLElement;
};

describe('list workflow creation', () => {
  it('keeps a failed create editable and locks the chosen template through draft seeding', async () => {
    const create = deferred();
    const seed = deferred();
    vi.mocked(createWorkflow).mockReturnValueOnce(create.promise)
      .mockResolvedValueOnce({ code: 200, data: workflows[0] } as never);
    vi.mocked(saveWorkflowDraft).mockReturnValueOnce(seed.promise);
    render(<MemoryRouter><Routes>
      <Route path="/" element={<WorkflowListPage />} />
      <Route path="/workflow/editor/1" element={<div>Opened editor</div>} />
    </Routes></MemoryRouter>);
    fireEvent.click(screen.getByTestId('create-workflow'));
    const dialog = within(await screen.findByRole('dialog'));
    const name = dialog.getByLabelText<HTMLInputElement>(enUS.workflow.list.col.name);
    const blank = dialog.getByRole<HTMLInputElement>('radio', { name: enUS.workflow.list.templateNone });
    expect(blank.checked).toBe(true);
    const template = dialog.getByRole<HTMLInputElement>('radio', { name: enUS.workflow.template.aiReview.safeName });
    fireEvent.click(template);
    expect(await dialog.findByText(enUS.workflow.template.aiReview.externalInputWarning)).toBeTruthy();
    fireEvent.change(name, { target: { value: 'New review' } });
    const submit = dialog.getByRole('button', { name: enUS.common.create });
    const cancel = dialog.getByRole<HTMLButtonElement>('button', { name: enUS.common.cancel });
    act(() => { fireEvent.click(submit); fireEvent.click(submit); });
    await waitFor(() => expect(name.disabled).toBe(true));
    expect(createWorkflow).toHaveBeenCalledTimes(1);
    expect(createWorkflow).toHaveBeenCalledWith({ name: 'New review' });
    expect(template.disabled).toBe(true);
    expect(cancel.disabled).toBe(true);
    await act(async () => create.resolve({ code: 409 } as never));
    expect(name.disabled).toBe(false);
    expect(name.value).toBe('New review');
    expect(template.checked).toBe(true);
    fireEvent.change(name, { target: { value: 'Another review' } });
    fireEvent.click(submit);
    await waitFor(() => expect(saveWorkflowDraft).toHaveBeenCalledWith(1, {
      expectedAbsent: true, baseVersion: 0, definition: templateById('aiReview')!.build(),
    }));
    expect(cancel.disabled).toBe(true);
    expect(blank.disabled).toBe(true);
    fireEvent.click(cancel);
    await act(async () => seed.resolve({ code: 500 } as never));
    expect(await screen.findByText('Opened editor')).toBeTruthy();
    expect(createWorkflow).toHaveBeenCalledTimes(2);
  });

  it('resets discarded drafts to the blank template', async () => {
    render(<MemoryRouter><ConfigProvider theme={{ token: { motion: false } }}><WorkflowListPage /></ConfigProvider></MemoryRouter>);
    const open = screen.getByTestId('create-workflow');
    fireEvent.click(open);
    const dialog = within(await screen.findByRole('dialog'));
    fireEvent.click(dialog.getByRole('radio', { name: enUS.workflow.template.restart.safeName }));
    fireEvent.click(dialog.getByRole('button', { name: enUS.common.cancel }));
    fireEvent.click(await screen.findByRole('button', { name: enUS.script.discard }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    fireEvent.click(open);
    expect((await screen.findByRole<HTMLInputElement>('radio', { name: enUS.workflow.list.templateNone })).checked).toBe(true);
    expect(createWorkflow).not.toHaveBeenCalled();
  });
});

describe('list publish request isolation', () => {
  it('locks dismissal only once publication starts', async () => {
    const pending = deferred();
    vi.mocked(getWorkflowDetail).mockResolvedValue(detail(1) as never);
    vi.mocked(publishWorkflow).mockReturnValueOnce(pending.promise);
    render(<MemoryRouter><WorkflowListPage /></MemoryRouter>);
    await screen.findByText('Workflow 1');
    fireEvent.click(await publishButton('Workflow 1'));
    const dialog = within(await screen.findByRole('dialog'));
    await dialog.findByText(enUS.workflow.publish.noIssues);
    const submit = dialog.getByRole('button', { name: (label) => label.endsWith(enUS.workflow.publish.confirm) });
    act(() => { fireEvent.click(submit); fireEvent.click(submit); });
    expect(publishWorkflow).toHaveBeenCalledTimes(1);
    const cancel = dialog.getByRole<HTMLButtonElement>('button', { name: enUS.common.cancel });
    expect(cancel.disabled).toBe(true);
    await act(async () => pending.resolve({ code: 449 } as never));
    expect(cancel.disabled).toBe(false);
  });

  it('keeps B and its validation token when cancelled A completes late', async () => {
    const a = deferred();
    vi.mocked(getWorkflowDetail).mockReturnValueOnce(a.promise).mockResolvedValueOnce(detail(2) as never);
    render(<MemoryRouter><WorkflowListPage /></MemoryRouter>);
    await screen.findByText('Workflow 1');
    fireEvent.click(await publishButton('Workflow 1'));
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: i18next.t('common.cancel') }));
    fireEvent.click(await publishButton('Workflow 2'));
    await waitFor(() => expect(validateWorkflow).toHaveBeenCalledWith(2, expect.anything()));
    await act(async () => { a.resolve(detail(1) as never); await a.promise; });
    const dialog = screen.getByRole('dialog');
    expect(within(dialog).getByText('Workflow 2')).toBeTruthy();
    expect(validateWorkflow).toHaveBeenCalledTimes(1);
    fireEvent.click(within(dialog).getByRole('button', { name: (label) => label.endsWith(i18next.t('workflow.publish.confirm')) }));
    await waitFor(() => expect(publishWorkflow).toHaveBeenCalledWith(2, { draftId: 20, baseVersion: 2, definitionSha256: 'sha-2' }));
  });

  it('does not reopen after cancellation while validation is pending', async () => {
    const validation = deferred();
    vi.mocked(getWorkflowDetail).mockResolvedValue(detail(1) as never);
    vi.mocked(validateWorkflow).mockReturnValue(validation.promise);
    render(<MemoryRouter><WorkflowListPage /></MemoryRouter>);
    await screen.findByText('Workflow 1');
    fireEvent.click(await publishButton('Workflow 1'));
    await waitFor(() => expect(validateWorkflow).toHaveBeenCalledTimes(1));
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: i18next.t('common.cancel') }));
    await act(async () => { validation.resolve({ code: 200, data: { valid: true, issues: [] } } as never); await validation.promise; });
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(publishWorkflow).not.toHaveBeenCalled();
  });
});
