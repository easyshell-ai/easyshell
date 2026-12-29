import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { Alert, Button, Form, Input, Modal, Space, Spin, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { askAboutOpsApproval, listOpsInquiries, type OpsInquirySnapshot } from '../../../api/aiOps';
import { getSessionEpoch } from '../../../api/request';
import { useVerifiedSession } from '../../../contexts/verifiedSession';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { newIdempotencyKey } from '../../../utils/idempotencyKey';
import MarkdownContent from '../../../components/MarkdownContent';
import '../ai-ops.css';

type Pending = { key: string; binding: string; revision: string };
const digest = (value: string) => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);

function readPending(scope: string): Pending | undefined {
  const raw = sessionStorage.getItem(scope);
  if (raw === null) return;
  const { key, binding, revision } = JSON.parse(raw);
  if (typeof key !== 'string' || !/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/i.test(key)
    || !digest(binding) || !digest(revision)) throw new Error('Invalid inquiry reference');
  return { key, binding, revision };
}

function forgetPending(scope: string, key: string) {
  if (readPending(scope)?.key === key) sessionStorage.removeItem(scope);
}

function failureCode(error: unknown) {
  const detail = error as { response?: { status?: number }; code?: number; status?: number };
  return detail?.response?.status ?? detail?.status ?? detail?.code;
}

function rejected(error: unknown) {
  const code = failureCode(error);
  return code != null && [400, 401, 403, 404, 409, 410, 422].includes(code);
}

function validSnapshot(data: OpsInquirySnapshot, taskId: string, pending?: Pending) {
  if (data?.taskId !== taskId || !digest(data.binding) || !digest(data.revision) || !Array.isArray(data.replies)) return false;
  const ids = new Set<number>();
  for (const reply of data.replies) {
    if (!Number.isSafeInteger(reply?.id) || reply.id <= 0 || ids.has(reply.id) || (reply.taskId != null && reply.taskId !== taskId)
      || typeof reply.question !== 'string' || typeof reply.answer !== 'string' || typeof reply.createdAt !== 'string') return false;
    ids.add(reply.id);
  }
  if (data.state === 'COMPLETED') return !!pending && pending.revision !== data.revision
    && data.replyId != null && Number.isSafeInteger(data.replyId) && data.replyId > 0;
  return data.replyId == null && (data.state === 'RUNNING' || (pending
    ? data.state === 'UNKNOWN' || data.state === 'FAILED' : data.state === 'READY'));
}

type InquiryProps = { sessionId: string; taskId: string; scope: string };
type InquiryView = { snapshot?: OpsInquirySnapshot; error?: string; posting?: boolean; discardKey?: string };
type InquiryAction = { question: string; snapshot: OpsInquirySnapshot } | { discard: string };

function InquiryModal({ sessionId, taskId, scope, close }: InquiryProps & { close: () => void }) {
  const { t } = useTranslation();
  const read = useRef<AbortController>(null);
  const post = useRef<AbortController>(null);
  const mounted = useRef(false);
  const binding = useRef<string>(null);
  const [epoch] = useState(getSessionEpoch);
  const [form] = Form.useForm<{ question: string }>();
  const [view, setView] = useState<InquiryView>({});
  const { snapshot, error, posting, discardKey } = view;
  const latestAnswer = useRef<HTMLElement>(null);
  const load = useCallback(async (action?: InquiryAction) => {
    if (!mounted.current || read.current || (action && post.current) || epoch !== getSessionEpoch()) return;
    const controller = new AbortController();
    const current = () => !controller.signal.aborted && epoch === getSessionEpoch() && (!read.current || read.current === controller);
    let pending: Pending | undefined;
    let failure = 'aiOps.inquiryStorage';
    const detachPost = () => {
      if (post.current !== controller) post.current?.abort();
      post.current = null;
    };
    try {
      if (action && 'discard' in action) forgetPending(scope, action.discard);
      pending = readPending(scope);
      const submission = action && 'question' in action && !pending ? action : undefined;
      let response;
      if (submission) {
        const { binding, revision } = submission.snapshot;
        pending = { key: newIdempotencyKey(), binding, revision };
        sessionStorage.setItem(scope, JSON.stringify(pending));
        post.current = controller;
        setView({ posting: true });
        failure = 'aiOps.inquiriesUnavailable';
        try {
          response = await askAboutOpsApproval(sessionId, { taskId, question: submission.question, revision }, pending.key, controller.signal);
        } catch (error) {
          if (rejected(error)) throw error;
        }
        if (!current()) return;
        if (rejected(response)) throw response;
        post.current = null;
      }
      // Reads may overtake a long POST. Once a read starts, it owns publication until it settles.
      if (response?.code !== 200) {
        read.current = controller;
        setView(previous => previous.posting || previous.snapshot?.state === 'RUNNING' ? previous : {});
        failure = 'aiOps.inquiriesUnavailable';
        response = await listOpsInquiries(sessionId, taskId, controller.signal, pending?.key);
      }
      if (!current()) return;
      if (response?.code !== 200 || response.errorCode || !validSnapshot(response.data, taskId, pending)) throw response;
      const data = response.data;
      const changed = (binding.current && binding.current !== data.binding) || (pending && pending.binding !== data.binding);
      const missing = data.state === 'COMPLETED' && !data.replies.some(reply => reply.id === data.replyId);
      if (changed || missing || (data.state !== 'RUNNING' && data.state !== 'UNKNOWN')) detachPost();
      if (pending && !changed && !missing && (data.state === 'COMPLETED' || data.state === 'FAILED')) {
        forgetPending(scope, pending.key);
      }
      binding.current = changed ? null : data.binding;
      if (changed || pending || action) form.resetFields();
      if (changed || missing) {
        setView({ error: 'aiOps.inquiryChanged', discardKey: changed ? pending?.key : undefined });
      } else if (data.state === 'UNKNOWN' && post.current) {
        // The read may have reached the server before the POST reserved its key.
        setView({ posting: true });
      } else {
        setView({ snapshot: data, discardKey: data.state === 'UNKNOWN' ? pending?.key : undefined });
      }
    } catch (error) {
      if (!current()) return;
      const submitting = post.current === controller;
      detachPost();
      const code = failureCode(error);
      if (rejected(error)) {
        binding.current = null;
        failure = code === 409 ? 'aiOps.inquiryChanged' : code === 400 || code === 422 ? 'aiOps.inquiryFailed' : 'task.confirmation.unavailable';
        if (submitting && pending && (code === 400 || code === 422)) {
          try { forgetPending(scope, pending.key); } catch { /* The next read can still reconcile this key. */ }
        }
      }
      form.resetFields();
      setView({ error: failure, discardKey: code === 409 ? pending?.key : undefined });
    } finally {
      if (read.current === controller) read.current = null;
      if (post.current === controller) post.current = null;
    }
  }, [epoch, form, scope, sessionId, taskId]);

  useLayoutEffect(() => {
    mounted.current = true;
    const refresh = () => void load();
    const timer = window.setTimeout(refresh, 0);
    window.addEventListener('focus', refresh);
    window.addEventListener('online', refresh);
    return () => {
      mounted.current = false;
      window.clearTimeout(timer);
      window.removeEventListener('focus', refresh);
      window.removeEventListener('online', refresh);
      read.current?.abort();
      post.current?.abort();
      read.current = null;
      post.current = null;
    };
  }, [load]);
  useEffect(() => {
    if (!view.posting && view.snapshot?.state !== 'RUNNING') return;
    const timer = window.setTimeout(() => void load(), 2000);
    return () => window.clearTimeout(timer);
  }, [load, view]);
  useLayoutEffect(() => { if (snapshot?.replyId) latestAnswer.current?.focus(); }, [snapshot?.replyId]);

  const running = snapshot?.state === 'RUNNING';
  const disabled = !snapshot || running || snapshot.state === 'UNKNOWN';
  const submit = ({ question }: { question: string }) => {
    if (!disabled && question.trim()) void load({ question: question.trim(), snapshot });
  };
  const replies = snapshot?.replies ?? [];
  const current = replies.find(reply => reply.id === snapshot?.replyId);
  const earlier = replies.filter(reply => reply.id !== current?.id);
  return <Modal open className="ops-editor" title={t('aiOps.askAboutPlan')} onCancel={close}
    onOk={() => form.submit()} okText={t('aiOps.inquirySubmit')} confirmLoading={posting} okButtonProps={{ disabled }}
    width="min(600px, calc(100vw - 24px))">
    <Space orientation="vertical" size={12} style={{ width: '100%' }}>
      <Typography.Text type="secondary">{t('aiOps.inquiryHint')}</Typography.Text>
      <Form form={form} layout="vertical" className="ops-form" onFinish={submit}>
        <Form.Item name="question" label={t('aiOps.inquiryQuestion')} rules={[{ required: true, whitespace: true }]}>
          <Input.TextArea rows={3} maxLength={2000} disabled={disabled} />
        </Form.Item>
      </Form>
      {!snapshot && !error && !posting && <Spin size="small" />}
      {(running || posting) && <span role="status">{t('aiOps.inquiryRunning')}</span>}
      {(error || discardKey) && <Alert type="warning" showIcon title={t(error ?? 'aiOps.inquiryUnknown')}
        action={<Button size="small" onClick={() => void load()}>{t('common.refresh')}</Button>} />}
      {discardKey && <Button onClick={() => void load({ discard: discardKey })}>{t('aiOps.inquiryNew')}</Button>}
      {snapshot?.state === 'FAILED' && <Alert type="error" showIcon title={t('aiOps.inquiryFailed')} />}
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

export default function OpsApprovalExtras({ inquirySession, taskId, reviewScript, onAlwaysApprove, loading }: {
  inquirySession?: string | null; taskId: string; reviewScript: (onReady: (ready: boolean) => void) => ReactNode;
  onAlwaysApprove?: () => void; loading: boolean;
}) {
  const { t } = useTranslation();
  const session = useVerifiedSession();
  const scope = session && inquirySession ? `easyshell:inquiry:${JSON.stringify([session.userId, inquirySession, taskId])}` : null;
  const [asking, setAsking] = useState<string>();
  const identity = scope && `${session?.epoch}:${scope}`;
  const [reviewing, setReviewing] = useState(false);
  const [scriptReady, setScriptReady] = useState(false);
  return <>
    {inquirySession && <Button disabled={!identity} onClick={() => identity && setAsking(identity)}>{t('aiOps.askAboutPlan')}</Button>}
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
    {inquirySession && scope && asking === identity && <InquiryModal key={identity} sessionId={inquirySession}
      scope={scope} taskId={taskId} close={() => setAsking(undefined)} />}
  </>;
}
