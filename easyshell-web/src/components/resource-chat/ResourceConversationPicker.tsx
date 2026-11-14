import { useState } from 'react';
import { Alert, Button, Empty, Input, Modal, Spin, Tag, theme } from 'antd';
import { useTranslation } from 'react-i18next';
import type { ResourceAgentVO } from '../../types/resourceAgent';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { RESOURCE_CHAT_TITLE_MAX_LENGTH, useResourceConversations } from './useResourceConversations';
import type { ResourceLocator } from './useResourceConversations';

export interface ResourceConversationPickerProps {
  open: boolean;
  onClose: () => void;
  onAfterClose?: () => void;
  locator: ResourceLocator;
  /** Receives opaque IDs and server qualification; the caller owns navigation/closing. */
  onSelect: (sessionId: string, resourceAgent: ResourceAgentVO) => void;
}

function PickerContent({ locator, onSelect }: Pick<ResourceConversationPickerProps, 'locator' | 'onSelect'>) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [title, setTitle] = useState('');
  const state = useResourceConversations(locator, onSelect);
  const qualification = state.resource?.qualification;
  return <div aria-busy={state.busy} style={{ display: 'grid', gap: 16, color: token.colorText }}>
    {state.expired && <Alert type="warning" title={t('resourceChat.expired', { defaultValue: 'Your account changed. Close and reopen to continue.' })} />}
    {state.error && <Alert type="error" title={t('resourceChat.error', { defaultValue: 'Could not complete the request. Close and reopen, or refresh available history.' })} />}
    {state.resource && <>
      <strong style={{ overflowWrap: 'anywhere' }}>{maskChatSecrets(state.resource.displayName)}</strong>
      <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
        {([
          ['history', t('resourceChat.history', { defaultValue: 'History' }), qualification?.historyReadable],
          ['conversation', t('resourceChat.conversation', { defaultValue: 'Conversation' }), qualification?.conversationAvailable],
          ['execution', t('resourceChat.execution', { defaultValue: 'Execution' }), qualification?.executionAvailable],
        ] as const).map(([key, label, available]) => <Tag key={key} color={available ? 'success' : 'default'}>
          {label}: {available ? t('resourceChat.available', { defaultValue: 'Available' }) : t('resourceChat.unavailable', { defaultValue: 'Unavailable' })}
        </Tag>)}
      </div>
      <p style={{ margin: 0, color: token.colorTextSecondary }}>{t('resourceChat.qualificationNotice', { defaultValue: 'Availability is checked by the server. Archived resources can retain readable history.' })}</p>
      <form onSubmit={event => { event.preventDefault(); void state.create(title); }} style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
        <label htmlFor="resource-chat-new-title" style={{ width: '100%' }}>{t('resourceChat.newTitle', { defaultValue: 'New conversation title' })}</label>
        <Input id="resource-chat-new-title" value={title} onChange={event => { setTitle(event.target.value); state.clearTitleError(); }} maxLength={RESOURCE_CHAT_TITLE_MAX_LENGTH}
          aria-invalid={state.titleTooLong} aria-describedby={state.titleTooLong ? 'resource-chat-title-error' : undefined}
          disabled={state.busy || state.expired || !qualification?.conversationAvailable} style={{ flex: '1 1 220px', minWidth: 0 }} />
        {state.titleTooLong && <span id="resource-chat-title-error" role="alert" style={{ width: '100%', color: token.colorError }}>
          {t('resourceChat.titleTooLong', { defaultValue: 'Use a conversation title of 128 characters or fewer.' })}
        </span>}
        <Button type="primary" htmlType="submit" disabled={state.busy || state.expired || !qualification?.conversationAvailable || !title.trim()}>
          {t('resourceChat.create', { defaultValue: 'Create new conversation' })}
        </Button>
      </form>
      <Button onClick={() => void state.refresh()} disabled={state.busy || state.expired} style={{ justifySelf: 'start' }}>
        {t('resourceChat.refresh', { defaultValue: 'Refresh history and availability' })}
      </Button>
      <section aria-label={t('resourceChat.history', { defaultValue: 'History' })} style={{ display: 'grid', gap: 8, maxHeight: '40vh', overflowY: 'auto' }}>
        {state.sessions.map(session => <Button key={session.id} block disabled={state.busy || state.expired || !qualification?.historyReadable}
          onClick={() => void state.select(session.id)} style={{ textAlign: 'start', whiteSpace: 'normal', height: 'auto', padding: 12, overflowWrap: 'anywhere' }}>
          {maskChatSecrets(session.title || t('resourceChat.untitled', { defaultValue: 'Untitled conversation' }))}
          {session.archivedAt && <Tag style={{ marginInlineStart: 8 }}>{t('resourceChat.archived', { defaultValue: 'Archived' })}</Tag>}
        </Button>)}
        {!state.busy && !state.sessions.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
          description={qualification?.historyReadable ? t('resourceChat.empty', { defaultValue: 'No conversations yet. Create one when you are ready.' }) : t('resourceChat.historyUnavailable', { defaultValue: 'History is unavailable.' })} />}
      </section>
    </>}
    {state.busy && <div role="status" aria-label={t('resourceChat.loading', { defaultValue: 'Loading resource conversations' })}><Spin /></div>}
  </div>;
}

/** One responsive modal at every width, with Ant Design focus trapping/Escape restoration. */
export function ResourceConversationPicker({ open, onClose, onAfterClose, locator, onSelect }: ResourceConversationPickerProps) {
  const { t } = useTranslation();
  return <Modal open={open} onCancel={onClose} afterClose={onAfterClose} footer={null} width="min(640px, calc(100vw - 24px))"
    title={t('resourceChat.title', { defaultValue: 'Resource conversations' })}
    focusable={{ trap: true, focusTriggerAfterClose: true }} keyboard mask={{ closable: false }} destroyOnHidden>
    {open && <PickerContent key={JSON.stringify([locator.type, locator.id])} locator={locator} onSelect={onSelect} />}
  </Modal>;
}

export default ResourceConversationPicker;
