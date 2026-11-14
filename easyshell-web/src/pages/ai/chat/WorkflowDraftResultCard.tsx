import { Alert, Button, Space } from 'antd';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { parseWorkflowDraftResult, workflowDraftResultRoutes } from './workflowToolResult';

export interface WorkflowDraftResultCardProps {
  /** Dedicated server-owned VO/SSE field only; shape validation does not establish provenance. */
  trustedWorkflowDraftResult: unknown;
}

export default function WorkflowDraftResultCard({ trustedWorkflowDraftResult }: WorkflowDraftResultCardProps) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const envelope = parseWorkflowDraftResult(trustedWorkflowDraftResult);
  if (!envelope) return null;
  const { status, validationValid } = envelope.result;
  const routes = workflowDraftResultRoutes(envelope);
  const validation = envelope.toolName === 'validateWorkflowDefinition';
  const invalidDefinition = validation && validationValid === false;
  const type = status === 'SUCCEEDED' ? (invalidDefinition ? 'warning' : validation && validationValid !== true ? 'info' : 'success')
    : status === 'CONFLICT' || status === 'INVALID' ? 'warning' : 'error';
  const label = status !== 'SUCCEEDED' ? status
    : validation ? (validationValid === true ? 'validationPassed' : validationValid === false ? 'validationFailed' : 'validationReceived')
      : envelope.toolName === 'createWorkflowDraft' ? 'created' : envelope.toolName === 'saveWorkflowDraft' ? 'saved' : 'read';
  return (
    <Alert type={type} showIcon message={t(`workflowDraftResult.${label}`)} description={
      routes.view || routes.edit ? <Space wrap>
        {routes.view && <Button size="small" onClick={() => navigate(routes.view!)}>{t('workflowDraftResult.view')}</Button>}
        {routes.edit && <Button size="small" onClick={() => navigate(routes.edit!)}>{t('workflowDraftResult.edit')}</Button>}
      </Space> : undefined
    } />
  );
}
