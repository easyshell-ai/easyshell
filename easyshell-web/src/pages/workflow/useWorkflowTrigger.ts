import { useCallback, useLayoutEffect, useRef, useState } from 'react';
import { message } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { getWorkflowDetail, getWorkflowVersion, triggerWorkflowRun } from './api';
import type { WorkflowVersionDetail } from './types';
import { useWorkflowOwner } from './useWorkflowOwner';

interface TriggerTarget {
  id: number;
  name: string;
  version: WorkflowVersionDetail;
  request: AbortController;
  owner: () => boolean;
}

/** Pin the published version and its input form to the same opening, including during validation. */
export function useWorkflowTrigger(scope?: number) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const ownsView = useWorkflowOwner(scope);
  const [target, setTarget] = useState<TriggerTarget | null>(null);
  const [loading, setLoading] = useState(false);
  const request = useRef<AbortController | null>(null);
  const pending = useRef<TriggerTarget | null>(null);
  useLayoutEffect(() => () => { request.current?.abort(); }, [scope]);

  const close = useCallback(() => {
    request.current?.abort();
    setTarget(null);
    setLoading(false);
  }, []);
  const open = useCallback(async ({ id, name }: { id: number; name: string }) => {
    if (!ownsView()) return;
    close();
    const controller = new AbortController();
    request.current = controller;
    const current = () => ownsView() && !controller.signal.aborted;
    try {
      const res = await getWorkflowDetail(id, controller.signal);
      if (!current()) return;
      if (res.code !== 200 || res.data?.workflow.id !== id) {
        message.error(res.message || t('workflow.list.fetchFailed'));
        return;
      }
      const versionId = res.data.workflow.currentVersionId;
      if (!versionId) {
        message.warning(t('workflow.trigger.notPublished'));
        return;
      }
      const version = await getWorkflowVersion(id, versionId, controller.signal);
      if (!current()) return;
      if (version.code !== 200 || !version.data?.definition || version.data.id !== versionId) {
        message.error(version.message || t('workflow.list.fetchFailed'));
        return;
      }
      setTarget({ id, name, version: version.data, request: controller, owner: ownsView });
    } catch {
      if (current()) message.error(t('workflow.list.fetchFailed'));
    }
  }, [close, ownsView, t]);

  const submit = async (input: Record<string, unknown>, idempotencyKey: string) => {
    if (!target || pending.current === target) return;
    const current = () => ownsView() && !target.request.signal.aborted;
    if (!current()) return;
    pending.current = target;
    setLoading(true);
    try {
      const res = await triggerWorkflowRun(target.id, { input, idempotencyKey, versionId: target.version.id });
      if (!current()) return;
      if (res.code === 200 && res.data) {
        message.success(t('workflow.trigger.success'));
        close();
        navigate(`/workflow/run/${res.data.id}`);
      } else if (res.code === 409) message.warning(t('workflow.trigger.notPublished'));
      else if (res.code === 429) message.warning(t('workflow.trigger.concurrency'));
      else message.error(res.message || t('workflow.trigger.failed'));
    } catch (error) {
      if (current()) throw error;
    } finally {
      if (pending.current === target) pending.current = null;
      if (current()) setLoading(false);
    }
  };
  return { target: target?.owner === ownsView ? target : null, loading, open, close, submit };
}
