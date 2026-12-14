import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Alert, Button, Form, Input, Modal, Space, Spin, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { operationError } from '../../../i18n/visibleError';
import { askAboutOpsApproval, isOpsIncidentSession, listOpsInquiries, type OpsInquiry } from '../../../api/aiOps';
import { getSessionEpoch } from '../../../api/request';
import { useOpsResource } from '../../../hooks/useOpsResource';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import MarkdownContent from '../../../components/MarkdownContent';
import '../ai-ops.css';

function InquiryModal({ sessionId, taskId, close }: { sessionId: string; taskId: string; close: () => void }) {
  const { t } = useTranslation();
  const load = useCallback(() => listOpsInquiries(sessionId), [sessionId]);
  const history = useOpsResource(load);
  const request = useRef<AbortController>(null);
  const [form] = Form.useForm<{ question: string }>();
  const [asking, setAsking] = useState(false);
  const [latest, setLatest] = useState<OpsInquiry>();
  const [error, setError] = useState('');
  const latestAnswer = useRef<HTMLElement>(null);
  useEffect(() => () => request.current?.abort(), []);
  useEffect(() => { if (latest) latestAnswer.current?.focus(); }, [latest]);
  const submit = async ({ question }: { question: string }) => {
    if (request.current) return;
    const controller = new AbortController();
    const epoch = getSessionEpoch();
    request.current = controller;
    setAsking(true);
    setError('');
    try {
      const response = await askAboutOpsApproval(sessionId, taskId, question.trim(), controller.signal);
      if (controller.signal.aborted || epoch !== getSessionEpoch()) return;
      if (response.code !== 200 || !response.data) {
        setError(operationError(t, response, response.code === 409 ? 'task.confirmation.unavailable' : 'aiOps.inquiryFailed'));
        return;
      }
      setLatest(response.data);
      form.resetFields();
      history.reload();
    } catch {
      if (!controller.signal.aborted && epoch === getSessionEpoch()) setError(t('aiOps.inquiryFailed'));
    } finally {
      request.current = null;
      if (!controller.signal.aborted && epoch === getSessionEpoch()) setAsking(false);
    }
  };
  const replies = history.data ?? [];
  const current = latest ?? replies.at(-1);
  const earlier = replies.filter(reply => reply.id !== current?.id);
  return <Modal open className="ops-editor" title={t('aiOps.askAboutPlan')} onCancel={close}
    onOk={() => form.submit()} okText={t('aiOps.inquirySubmit')} confirmLoading={asking}
    width="min(600px, calc(100vw - 24px))">
    <Space orientation="vertical" size={12} style={{ width: '100%' }}>
      <Typography.Text type="secondary">{t('aiOps.inquiryHint')}</Typography.Text>
      <Form form={form} layout="vertical" className="ops-form" onFinish={submit}>
        <Form.Item name="question" label={t('aiOps.inquiryQuestion')} rules={[{ required: true, whitespace: true }]}>
          <Input.TextArea rows={3} maxLength={2000} disabled={asking} />
        </Form.Item>
      </Form>
      {history.loading && <Spin size="small" />}
      {history.error && <Alert type="warning" showIcon title={t('aiOps.inquiriesUnavailable')}
        action={<Button size="small" onClick={history.reload}>{t('common.retry')}</Button>} />}
      {error && <Alert type="error" showIcon title={error} />}
      {current && <article className="ops-inquiry-reply" ref={latestAnswer} tabIndex={-1} aria-live="polite">
        <Typography.Text strong>{maskChatSecrets(current.question)}</Typography.Text>
        <MarkdownContent content={maskChatSecrets(current.answer)} hideImages />
      </article>}
      {!!earlier.length && <details className="ops-raw">
        <summary>{t('aiOps.inquiryHistory')} · {earlier.length}</summary>
        {earlier.map(reply => <article key={reply.id} className="ops-inquiry-reply">
          <Typography.Text strong>{maskChatSecrets(reply.question)}</Typography.Text>
          <MarkdownContent content={maskChatSecrets(reply.answer)} hideImages />
        </article>)}
      </details>}
    </Space>
  </Modal>;
}

export default function OpsApprovalExtras({ sessionId, taskId, reviewScript, onAlwaysApprove, loading }: {
  sessionId?: string | null; taskId: string; reviewScript: (onReady: (ready: boolean) => void) => ReactNode;
  onAlwaysApprove?: () => void; loading: boolean;
}) {
  const { t } = useTranslation();
  const [asking, setAsking] = useState(false);
  const [reviewing, setReviewing] = useState(false);
  const [scriptReady, setScriptReady] = useState(false);
  const inquirySession = isOpsIncidentSession(sessionId) ? sessionId : null;
  return <>
    {inquirySession && <Button onClick={() => setAsking(true)}>{t('aiOps.askAboutPlan')}</Button>}
    {onAlwaysApprove && <Button onClick={() => { setScriptReady(false); setReviewing(true); }} loading={loading}
      aria-description={t('aiOps.alwaysAllowHint')}>
      {t('aiOps.alwaysAllow')}
    </Button>}
    {reviewing && onAlwaysApprove && <Modal open className="ops-editor" title={t('aiOps.alwaysAllow')}
      okText={t('common.confirm')} okButtonProps={{ disabled: !scriptReady }} confirmLoading={loading} onCancel={() => setReviewing(false)}
      onOk={() => { if (scriptReady) { setReviewing(false); onAlwaysApprove(); } }} width="min(560px, calc(100vw - 24px))">
      <div className="ops-stack">
        <Typography.Paragraph>{t('aiOps.alwaysAllowHint')}</Typography.Paragraph>
        {reviewScript(setScriptReady)}
      </div>
    </Modal>}
    {inquirySession && asking && <InquiryModal key={`${inquirySession}:${taskId}`} sessionId={inquirySession}
      taskId={taskId} close={() => setAsking(false)} />}
  </>;
}
