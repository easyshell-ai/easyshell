import { Button, Modal, Tag, message } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { changeAlertAdoption, getMonitorImpact, type MonitorProbe, type MonitorRow } from '../../api/monitor';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { opsComparator } from '../ai/opsPresentation';
import { monitorError } from './monitorError';
import { notificationLabel } from './probeFields';

type Change = Parameters<typeof changeAlertAdoption>[1];

// Offer only a complete, standalone mapping. The server rechecks equivalence, drainage and the shadow reading.
function actions(probe: MonitorProbe, row: MonitorRow): Change[] {
  const { triggerMode, collectionRevision, version: probeVersion } = probe;
  if (probe.kind !== 'SHELL' || probe.managed || row.probe.managed || !probe.alertJson?.trim()
    || !probe.scriptContent?.trim() || !probe.targetGeneration || probe.target !== probe.targetAgentId
    || !collectionRevision || !triggerMode || row.probe.id !== probe.id || row.probe.version !== probeVersion
    || row.probe.collectionRevision !== collectionRevision || row.planCount || row.firing
    || row.rules.length !== row.ruleCount || row.ruleCount !== (triggerMode === 'SHADOW' ? 2 : 1)
    || row.rules.some(rule => rule.firing || !rule.subscriptions.length
      || rule.subscriptions.some(sub => sub.planId || !sub.destination.startsWith('NOTIFY:')))) return [];

  const lock = { probeVersion, collectionRevision };
  const alert = row.rules.find(rule => rule.source === 'ALERT');
  if (triggerMode === 'LEGACY') {
    return probe.enabled && alert?.eligible && !row.shellAllowed ? [{ ...lock, action: 'SHADOW', allowShell: true }] : [];
  }
  const trigger = row.rules.find(rule => rule.source === 'TRIGGER');
  if (!trigger?.id) return [];
  const triggerId = trigger.id;
  const rollback: Change = { ...lock, action: 'ROLLBACK', triggerId };
  if (triggerMode === 'SHADOW' && alert) {
    return probe.enabled && alert.eligible && row.shellAllowed && trigger.reason === 'SHADOW'
      ? [{ ...lock, action: 'CUTOVER', triggerId, allowShell: true }, rollback] : [rollback];
  }
  return triggerMode === 'ACTIVE' && row.shellAllowed && trigger.enabled && trigger.consecutive === 1
    && trigger.recoveryConsecutive === 1 && trigger.recoveryThreshold == null
    && trigger.subscriptions.every(sub => sub.enabled) ? [rollback] : [];
}

export default function ShellAlertAdoption({ probe, row, refresh }: {
  probe: MonitorProbe; row: MonitorRow; refresh: () => void;
}) {
  const { t } = useTranslation();
  const [modal, contextHolder] = Modal.useModal();
  const [previewing, setPreviewing] = useState(false);
  const available = actions(probe, row);
  const canFreeze = probe.triggerMode === 'ACTIVE' && probe.kind === 'SHELL' && !probe.managed && probe.enabled
    && row.probe.id === probe.id && row.probe.version === probe.version && !row.firing
    && !!probe.collectionRevision && row.probe.collectionRevision === probe.collectionRevision;
  if (!available.length && !canFreeze) return null;
  const rule = row.rules.find(item => item.source === 'TRIGGER') ?? row.rules[0];
  const channels = rule?.subscriptions.map(sub => {
    const key = sub.destination.slice(7);
    return t(notificationLabel(key), { defaultValue: maskChatSecrets(key) });
  });
  const confirm = (change: Change, scope?: string) => {
    modal.confirm({
      title: `${t(`monitorRules.${change.action}`)} · ${maskChatSecrets(probe.name)}`,
      content: <div className="monitor-consent-scope">
        <p>{t(`monitorRules.${change.action}Hint`)}</p>
        {'allowShell' in change && <p>{t('monitorRules.allowShell', { revision: change.collectionRevision })}</p>}
        {change.action === 'FREEZE' ? <strong>{scope}</strong> : <>
          <strong>{maskChatSecrets(rule.metric)} {opsComparator(rule.comparator)} {rule.threshold} {rule.unit}</strong>
          <div>{channels?.join(' · ')}</div>
        </>}
      </div>,
      okButtonProps: { danger: change.action === 'FREEZE' },
      okText: t('common.confirm'), cancelText: t('common.cancel'), focusable: { autoFocusButton: 'cancel' },
      onOk: async () => {
        try {
          const result = await changeAlertAdoption(probe.id, change);
          if (result.code === 200) message.success(t('common.updateSuccess'));
          else message.error(monitorError(t, result, 'common.operationFailed'));
        } catch {
          message.error(t('common.operationFailed'));
        } finally {
          refresh();
        }
      },
    });
  };
  const previewFreeze = async () => {
    if (!probe.collectionRevision || previewing) return;
    setPreviewing(true);
    try {
      const { code, data } = await getMonitorImpact(probe.id);
      if (code !== 200 || !data?.adoptionTriggerId || !data.token) {
        message.error(t('errors.VERSION_CONFLICT'));
        refresh();
        return;
      }
      const scope = t('monitorRules.counts', { rules: data.ruleCount, plans: data.planCount });
      confirm({ action: 'FREEZE', probeVersion: probe.version, collectionRevision: probe.collectionRevision,
        triggerId: data.adoptionTriggerId, impactToken: data.token }, scope);
    } catch {
      message.error(t('common.operationFailed'));
    } finally {
      setPreviewing(false);
    }
  };
  return <section className="es-detail-section monitor-adoption">
    {contextHolder}
    <div className="monitor-flex">
      <h3 className="es-detail-section-title">{t('monitorRules.adoption')}</h3>
      <Tag>{t(probe.triggerMode === 'LEGACY' ? 'monitorRules.ALERT'
        : probe.triggerMode === 'SHADOW' ? 'monitorRules.shadow' : 'monitorRules.rules')}</Tag>
    </div>
    {probe.triggerMode === 'SHADOW' && <span>{t('monitorRules.shadowReading')}</span>}
    <div className="monitor-flex">
      {available.map(change => <Button key={change.action} onClick={() => confirm(change)}>
        {t(`monitorRules.${change.action}`)}
      </Button>)}
      {canFreeze && <Button danger loading={previewing} onClick={previewFreeze}>{t('monitorRules.FREEZE')}</Button>}
    </div>
  </section>;
}
