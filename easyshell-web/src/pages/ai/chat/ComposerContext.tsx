import { useCallback, useRef, useState, type ComponentRef, type ReactNode } from 'react';
import { Button, Dropdown, Modal, Tag } from 'antd';
import {
  ApiOutlined, BookOutlined, CloseOutlined, FileSearchOutlined, FolderOpenOutlined, GlobalOutlined,
  PaperClipOutlined, PlusOutlined, RobotOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { MAX_CHAT_ATTACHMENTS, type PendingChatAttachment } from '../../../api/chatAttachments';
import AttachmentLibrary from '../../../components/conversation/AttachmentLibrary';
import libraryLabels from '../../../i18n/attachmentLibrary.json';
import { chatConnectorLabels } from '../../../i18n/chatConnectors';
import { normalizeLanguage } from '../../../i18n/localeResources';
import ComposerResourcePicker, { QueryPreview } from './ComposerResourcePicker';
import { ComposerSheet, ComposerSheetOption } from './ComposerSheet';
import ReferencePicker, { referencePickerLabels } from './ReferencePicker';
import type { ResourceChoice, useComposerDraft } from './useComposerDraft';

type Draft = ReturnType<typeof useComposerDraft>;
type Picker = keyof Draft['menu']['enabled'];
type ContextItem = { key: Picker | 'attachment'; icon: ReactNode; label: string; disabled: boolean };

function useContextLabels() {
  const { t, i18n } = useTranslation();
  const language = normalizeLanguage(i18n?.resolvedLanguage || i18n?.language);
  const source = chatConnectorLabels(language);
  const reference = referencePickerLabels(language);
  const titles = {
    attachment: t('workspace.composer.upload'), library: libraryLabels[language].title,
    mcp: t('workspace.composer.useMcp'), skill: t('workspace.composer.useSkill'), knowledge: t('workspace.composer.useKnowledge'),
    reference: reference.add, record: reference.record, block: reference.block, connector: source.useSource,
  };
  return { t, titles, source, reference };
}

export function ComposerTags({ tags, focusInput }: { tags: Draft['tags']; focusInput: () => void }) {
  const { t, titles, source, reference } = useContextLabels();
  const { resources, references, unavailable, hintId, readOnly, source: pinned, undo } = tags;
  const sourceName = pinned?.label || titles.connector;
  const removeLabel = (label: string) => `${t('common.remove')}: ${label}`;
  const apply = (change: () => void) => { change(); focusInput(); };
  return <>
    {!!resources.length && <div className="workspace-composer-resource-tags">
      {resources.map(({ kind, label, remove }) => <Tag key={kind} closable={{ 'aria-label': removeLabel(label || titles[kind]) }}
        onClose={() => apply(remove)}>{label || titles[kind]}</Tag>)}
    </div>}
    {!!references.length && <div className="workspace-composer-resource-tags workspace-composer-sources" aria-live="polite">
      {references.map(({ kind, label, remove }) => <button key={kind} className="workspace-composer-source" type="button"
        aria-label={removeLabel(label || titles[kind])} title={label || titles[kind]} disabled={readOnly} onClick={() => apply(remove)}>
        <FileSearchOutlined aria-hidden /><bdi>{label || titles[kind]}</bdi><CloseOutlined aria-hidden />
      </button>)}
      <span id={pinned ? undefined : hintId}>{reference.readOnly}</span>
    </div>}
    {(pinned || undo) && <div className="workspace-composer-resource-tags workspace-composer-sources" aria-live="polite">
      {pinned && <button className="workspace-composer-source" type="button"
        aria-label={removeLabel(sourceName)} title={sourceName} onClick={() => apply(pinned.remove)}>
        <GlobalOutlined aria-hidden /><bdi>{sourceName}</bdi><CloseOutlined aria-hidden />
      </button>}
      {undo && <Button type="link" size="small" aria-label={`${source.undo}: ${undo.label}`}
        onClick={() => apply(undo.restore)}>{source.undo}</Button>}
      {pinned && <span id={hintId}>{pinned.conflict ? source.conflict
        : pinned.unavailable ? t('workspace.composer.unavailableSelection') : source.sharing}
        {pinned.queryIds && <QueryPreview ids={pinned.queryIds} labels={source} />}</span>}
    </div>}
    {unavailable && !pinned && <div className="workspace-attachment-hint">{t('workspace.composer.unavailableSelection')}</div>}
  </>;
}

function MobileContextItems({ items, choose }: { items: ContextItem[]; choose: (kind: ContextItem['key']) => void }) {
  return items.map(item => (
    <ComposerSheetOption key={item.key} icon={item.icon} disabled={item.disabled} onClick={() => choose(item.key)}>
      {item.label}
    </ComposerSheetOption>
  ));
}

export function ComposerContextMenu({ menu, mobile, attachments, upload, focusInput }: {
  menu: Draft['menu'];
  mobile: boolean;
  attachments: PendingChatAttachment[];
  upload?: () => void;
  focusInput: () => void;
}) {
  const { t, titles } = useContextLabels();
  const { enabled, disabled, picker, open, select, showConnector, showLibrary } = menu;
  const [expanded, setExpanded] = useState(false);
  const trigger = useRef<ComponentRef<typeof Button>>(null);
  const pendingFocus = useRef<{ separate: boolean; confirmed: boolean } | null>(null);
  const afterClose = useCallback((separate = false) => {
    // Opening a reference or library closes the mobile menu first.
    const target = pendingFocus.current;
    if (!target || target.separate !== separate) return;
    pendingFocus.current = null;
    if (target.confirmed) focusInput();
    else trigger.current?.focus({ preventScroll: true });
  }, [focusInput]);
  const close = () => { setExpanded(false); open(undefined); };
  const confirm = (choice: ResourceChoice) => {
    if (pendingFocus.current) pendingFocus.current.confirmed = true;
    select(choice);
  };
  const choose = (kind: Picker | 'attachment') => {
    setExpanded(false);
    if (kind === 'attachment') return upload?.();
    if (!enabled[kind]) return;
    pendingFocus.current = { separate: kind === 'reference' || kind === 'library', confirmed: false };
    open(kind);
  };
  const items: ContextItem[] = [];
  const add = (key: Picker, icon: ReactNode) => items.push({ key, icon, label: titles[key], disabled: !enabled[key] });
  if (upload) items.push({ key: 'attachment', icon: <PaperClipOutlined aria-hidden />, label: titles.attachment, disabled: !menu.canAttach });
  if (showLibrary) add('library', <FolderOpenOutlined aria-hidden />);
  add('mcp', <ApiOutlined aria-hidden />);
  add('skill', <RobotOutlined aria-hidden />);
  add('knowledge', <BookOutlined aria-hidden />);
  add('reference', <FileSearchOutlined aria-hidden />);
  if (showConnector) add('connector', <GlobalOutlined aria-hidden />);

  const visible = expanded && !disabled;
  const title = t('workspace.composer.addContext');
  const button = <Button ref={trigger} type="text" size="small" icon={<PlusOutlined aria-hidden />} aria-label={title}
    aria-expanded={visible || (mobile && !!picker)} aria-haspopup={mobile ? 'dialog' : 'menu'} disabled={disabled}
    onClick={mobile ? () => {
      pendingFocus.current = { separate: false, confirmed: false };
      setExpanded(true);
    } : undefined} />;
  const catalog = picker === 'reference' || picker === 'library' ? undefined : picker;
  const library = picker === 'library' && <AttachmentLibrary picker={{
    remaining: MAX_CHAT_ATTACHMENTS - attachments.length,
    attached: attachments.flatMap(item => item.attachment ? [item.attachment.id] : []),
    onAdd: files => confirm({ kind: 'library', files }),
  }} />;
  return <>
    {mobile ? button : <Dropdown trigger={['click']} autoFocus placement="topLeft" open={visible}
      onOpenChange={setExpanded} menu={{ items, onClick: ({ key, domEvent }) => {
        // Enter must not also activate the newly focused modal control.
        if (key !== 'attachment' && domEvent.type === 'keydown') domEvent.preventDefault();
        const item = items.find(item => item.key === key);
        if (item && !item.disabled) choose(item.key);
      } }}>{button}</Dropdown>}
    <ComposerResourcePicker mobile={mobile} kind={catalog} title={catalog ? titles[catalog] : title}
      onSelect={confirm} onClose={close} afterClose={afterClose}
      menu={mobile && visible && <MobileContextItems items={items} choose={choose} />} />
    <ReferencePicker open={picker === 'reference'} mobile={mobile} onSelect={confirm}
      onClose={close} afterClose={() => afterClose(true)} />
    {showLibrary && (mobile
      ? <ComposerSheet title={titles.library} open={!!library} onClose={close} afterClose={() => afterClose(true)}>
          {library}
        </ComposerSheet>
      : <Modal title={titles.library} open={!!library} footer={null} destroyOnHidden
          focusable={{ focusTriggerAfterClose: false, trap: true }} onCancel={close}
          afterClose={() => afterClose(true)}>{library}</Modal>)}
  </>;
}
