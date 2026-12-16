import { cloneElement, type ComponentProps, type ReactElement, type ReactNode } from 'react';
import { CheckOutlined } from '@ant-design/icons';
import { Drawer, Popover } from 'antd';
import { useTranslation } from 'react-i18next';

export function ComposerSheet({ title, open, onClose, children, footer, compact = false }: {
  title: string;
  open: boolean;
  onClose: () => void;
  children: ReactNode;
  footer?: ReactNode;
  compact?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <Drawer
      title={title}
      placement="bottom"
      size="auto"
      push={false}
      open={open}
      onClose={onClose}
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
