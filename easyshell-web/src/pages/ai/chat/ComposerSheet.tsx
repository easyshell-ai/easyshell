import { cloneElement, useCallback, useEffect, useRef, type ComponentProps, type ReactElement, type ReactNode } from 'react';
import { CheckOutlined } from '@ant-design/icons';
import { Drawer, Popover } from 'antd';
import { useTranslation } from 'react-i18next';

export function ComposerSheet({ title, open, onClose, afterClose, children, footer, compact = false }: {
  title: string;
  open: boolean;
  onClose: () => void;
  afterClose?: () => void;
  children: ReactNode;
  footer?: ReactNode;
  compact?: boolean;
}) {
  const { t } = useTranslation();
  const panelRef = useRef<HTMLDivElement>(null);
  const closePending = useRef(false);
  const finishClose = useCallback(() => {
    if (open || !closePending.current) return;
    closePending.current = false;
    afterClose?.();
  }, [open, afterClose]);
  useEffect(() => {
    if (open) closePending.current = true;
    // Escape during entry can unmount the panel before the animation callback fires.
    else if (!panelRef.current) finishClose();
  }, [open, finishClose]);

  return (
    <Drawer
      panelRef={panelRef}
      title={title}
      placement="bottom"
      size="auto"
      push={false}
      open={open}
      onClose={onClose}
      // A picker with its own close handler restores focus to the trigger or the draft.
      focusable={afterClose ? { focusTriggerAfterClose: false, trap: true } : undefined}
      afterOpenChange={visible => { if (!visible) finishClose(); }}
      closable={{ 'aria-label': t('common.close'), placement: 'end' }}
      destroyOnHidden
      footer={footer}
      classNames={{
        wrapper: `workspace-composer-sheet-wrap${compact ? ' is-compact' : ''}`,
        section: 'workspace-composer-sheet',
        header: 'workspace-composer-sheet-header',
        body: 'workspace-composer-sheet-body',
        footer: 'workspace-composer-sheet-footer',
      }}
    >
      {children}
    </Drawer>
  );
}

export function ComposerSheetOption({ children, selected, disabled, icon, onClick }: {
  children: ReactNode;
  selected?: boolean;
  disabled?: boolean;
  icon?: ReactNode;
  onClick: () => void;
}) {
  return (
    <button className="workspace-composer-sheet-option" type="button" aria-pressed={selected} disabled={disabled} onClick={onClick}>
      {icon}
      <span>{children}</span>
      {selected && <CheckOutlined aria-hidden />}
    </button>
  );
}

export function ComposerPopup({ mobile, title, open, onOpenChange, content, children }: {
  mobile: boolean;
  title: string;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  content: ReactNode;
  children: ReactElement<ComponentProps<'button'>>;
}) {
  if (!mobile) {
    return <Popover trigger="click" placement="topLeft" arrow={false} open={open} onOpenChange={onOpenChange}
      content={content}>{children}</Popover>;
  }
  return <>
    {cloneElement(children, { onClick: () => onOpenChange(true), 'aria-haspopup': 'dialog' })}
    <ComposerSheet title={title} open={open} onClose={() => onOpenChange(false)}>{content}</ComposerSheet>
  </>;
}
