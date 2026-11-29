import { useEffect, useMemo, useState, useSyncExternalStore } from 'react';
import { Alert, Card, Space, Spin, Typography } from 'antd';
import { useParams, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { isWorkflowDecimalId, isWorkflowDigest } from '../../ai/chat/workflowToolResult';
import { getWorkflowVersion } from '../api';
import { definitionToFlow } from '../graph';
import type { WorkflowVersionDetail } from '../types';
import WorkflowCanvas from '../editor/canvas/WorkflowCanvas';
import '../workflow.css';

const noop = () => undefined;

export default function WorkflowVersionViewer() {
  const { id, versionId } = useParams<{ id: string; versionId: string }>();
  const [search] = useSearchParams();
  const { t } = useTranslation();
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  const digest = search.get('expectDigest');
  const baseVersion = search.get('expectBaseVersion');
  const valid = isWorkflowDecimalId(id) && isWorkflowDecimalId(versionId)
    && (digest === null || (search.getAll('expectDigest').length === 1 && isWorkflowDigest(digest)))
    && (baseVersion === null || (search.getAll('expectBaseVersion').length === 1
      && /^(0|[1-9]\d*)$/.test(baseVersion) && Number.isSafeInteger(Number(baseVersion))));
  const key = JSON.stringify([id, versionId, digest, baseVersion, epoch]);
  const [loaded, setLoaded] = useState<{ key: string; version?: WorkflowVersionDetail; error?: string } | null>(null);
  useEffect(() => {
    if (!valid) return;
    let cancelled = false;
    const current = () => !cancelled && getSessionEpoch() === epoch;
    getWorkflowVersion(Number(id), Number(versionId)).then((res) => {
      if (!current()) return;
      if (res.code === 200 && res.data?.id === Number(versionId) && res.data.definition) {
        setLoaded({ key, version: res.data });
      } else setLoaded({ key, error: res.code === 403 ? 'forbidden' : res.code === 404 ? 'notFound' : 'unavailable' });
    }).catch(() => { if (current()) setLoaded({ key, error: 'unavailable' }); });
    return () => { cancelled = true; };
  }, [id, versionId, valid, key, epoch]);
  const current = loaded?.key === key ? loaded : null;
  const version = valid ? current?.version : undefined;
  const flow = useMemo(() => version ? definitionToFlow(version.definition) : null, [version]);
  const changed = version && ((digest !== null && version.definitionSha256?.toLowerCase() !== digest.toLowerCase())
    || (baseVersion !== null && version.baseVersion !== Number(baseVersion)));
  const error = !valid ? 'invalidReference' : current?.error;
  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Typography.Title level={3}>{t('workflowVersionViewer.title')}</Typography.Title>
      <Alert type="info" showIcon message={t('workflowVersionViewer.readOnly')} />
      {error ? <Alert type="error" showIcon message={t(`workflowVersionViewer.${error}`)} />
        : !version || !flow ? <Spin /> : <>
          {changed && <Alert type="warning" showIcon message={t('workflowVersionViewer.changed')} />}
          <Card size="small" title={t('workflowVersionViewer.definition')} styles={{ body: { padding: 0, height: 460 } }}>
            <WorkflowCanvas nodes={flow.nodes} edges={flow.edges} readOnly
              connectionContext={{ nodes: version.definition.nodes, edges: version.definition.edges }}
              onNodesChange={noop} onEdgesChange={noop} onConnect={noop} onDropNode={noop}
              onMoveNodes={noop} onRequestDelete={noop} onCopyNodes={noop} onPasteNodes={noop}
              onDuplicateNodes={noop} onOpenNodeConfig={noop} onEditEdge={noop}
              onUndo={noop} onRedo={noop} onSave={noop} />
          </Card>
        </>}
    </Space>
  );
}
