import React from 'react';
import { Button } from 'antd';
import { CloseOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { AiChatQueueItem } from '../../../api/ai';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { splitDraftResources } from '../../../utils/chatResources';

export interface ChatQueueGroups {
  steer: AiChatQueueItem[];
  queue: AiChatQueueItem[];
}

/** Older servers omit delivery; rows without it are durable queue rows. */
function groupChatQueue(items: AiChatQueueItem[]): ChatQueueGroups {
  return {
    steer: items.filter(item => item.delivery === 'steer'),
    queue: items.filter(item => item.delivery !== 'steer'),
  };
}

interface ChatQueueStripProps {
  items: AiChatQueueItem[];
  /** A tool call is currently running; steering waits for it to finish. */
  toolExecutionActive?: boolean;
  deliveryLocked?: boolean;
  onEdit: (item: AiChatQueueItem) => void;
  onSendNow: (item: AiChatQueueItem) => void;
  onRetry: (id: number) => void;
  onRemove: (id: number) => void;
}

/**
 * Server-owned queue projection. Steer rows wait for the next model step and never
 * expose "send now"; queue rows wait for the current answer to finish.
 */
const ChatQueueStrip: React.FC<ChatQueueStripProps> = ({
  items, toolExecutionActive = false, deliveryLocked = false, onEdit, onSendNow, onRetry, onRemove,
}) => {
  const { t } = useTranslation();
  const groups = groupChatQueue(items);
  if (!items.length) return null;

  const renderItem = (item: AiChatQueueItem) => {
    const steer = item.delivery === 'steer';
    return <div className="workspace-queued-item" key={item.id} data-delivery={steer ? 'steer' : 'queue'}>
      <span className="workspace-queued-text">{maskChatSecrets(splitDraftResources(item.message).body)}</span>
      {item.state === 'FAILED' && <span className="workspace-queued-state">{t('workspace.queue.failedState')}</span>}
      {item.state === 'FAILED' && <Button type="text" size="small" disabled={deliveryLocked} onClick={() => onRetry(item.id)}>
        {t('common.retry')}
      </Button>}
      {!steer && <Button type="text" size="small" onClick={() => onEdit(item)} disabled={deliveryLocked || item.state !== 'PENDING'}>
        {t('common.edit')}
      </Button>}
      {!steer && <Button type="text" size="small" onClick={() => onSendNow(item)} disabled={deliveryLocked || item.state !== 'PENDING'}>
        {t('workspace.sendNow')}
      </Button>}
      <Button type="text" size="small" disabled={deliveryLocked} icon={<CloseOutlined />} aria-label={t('workspace.removeQueued')}
        onClick={() => onRemove(item.id)} />
    </div>;
  };

  const group = (delivery: 'steer' | 'queue', groupItems: AiChatQueueItem[], hint: string) => groupItems.length
    ? <div className="workspace-queued-group" data-delivery={delivery} aria-label={t(delivery === 'steer'
      ? 'workspace.queue.groupSteer' : 'workspace.queue.groupQueue')}>
      <div className="workspace-queued-group-title">
        <span>{t(delivery === 'steer' ? 'workspace.queue.groupSteer' : 'workspace.queue.groupQueue')}</span>
        <span>{hint}</span>
      </div>
      {groupItems.map(renderItem)}
    </div>
    : null;

  return <div className="workspace-queued-strip" aria-label={t('workspace.queuedTitle')}>
    <div className="workspace-queued-head">
      <span>{t('workspace.queuedTitle')} ({items.length})</span>
      <span>{t('workspace.queuedHint')}</span>
    </div>
    {group('steer', groups.steer, t(toolExecutionActive ? 'workspace.queue.steerAfterTool' : 'workspace.queue.steerNextStep'))}
    {group('queue', groups.queue, t('workspace.queue.afterRun'))}
  </div>;
};

export default ChatQueueStrip;
