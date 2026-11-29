import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import WorkflowDraftResultCard from './WorkflowDraftResultCard';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
afterEach(cleanup);
function Location() { return <output>{useLocation().pathname}</output>; }
const value = { schemaVersion: 1, callId: 'c1', toolName: 'saveWorkflowDraft', result: {
  status: 'SUCCEEDED', code: 'WORKFLOW_DRAFT_SAVED', resourceRef: { type: 'workflow', id: '12', versionId: '34' },
  draftId: 34, baseVersion: 2, definitionSha256: 'a'.repeat(64),
} };
function show(trustedWorkflowDraftResult: unknown) {
  return render(<MemoryRouter><WorkflowDraftResultCard trustedWorkflowDraftResult={trustedWorkflowDraftResult} /><Location /></MemoryRouter>);
}
it('navigates to the local viewer and current-draft editor', () => {
  show(value);
  fireEvent.click(screen.getByRole('button', { name: 'workflowDraftResult.view' }));
  expect(screen.getByRole('status').textContent).toBe('/workflow/view/12/versions/34');
  fireEvent.click(screen.getByRole('button', { name: 'workflowDraftResult.edit' }));
  expect(screen.getByRole('status').textContent).toBe('/workflow/editor/12');
});
it('shows validation failure without treating the tool call as failed or offering actions', () => {
  show({ ...value, toolName: 'validateWorkflowDefinition', result: { ...value.result, validationValid: false } });
  expect(screen.getByText('workflowDraftResult.validationFailed')).toBeTruthy();
  expect(screen.queryByRole('button')).toBeNull();
});
it('does not offer navigation for conflicts or unknown envelopes', () => {
  const view = show({ ...value, result: { ...value.result, status: 'CONFLICT' } });
  expect(screen.getByText('workflowDraftResult.CONFLICT')).toBeTruthy();
  expect(screen.queryByRole('button')).toBeNull();
  view.unmount();
  show(JSON.stringify(value));
  expect(screen.queryByRole('button')).toBeNull();
  expect(screen.queryByRole('alert')).toBeNull();
});
it('shows a neutral validation result when validationValid is absent', () => {
  show({ ...value, toolName: 'validateWorkflowDefinition' });
  expect(screen.getByText('workflowDraftResult.validationReceived')).toBeTruthy();
  expect(screen.queryByText('workflowDraftResult.validationPassed')).toBeNull();
  expect(document.querySelector('.ant-alert-info')).toBeTruthy();
});
it('does not use validationValid to label a save as validation', () => {
  show({ ...value, result: { ...value.result, validationValid: false } });
  expect(screen.getByText('workflowDraftResult.saved')).toBeTruthy();
});
