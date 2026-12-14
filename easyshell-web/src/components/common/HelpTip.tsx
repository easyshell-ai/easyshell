import { Button, Popover, Tooltip } from 'antd';
import { QuestionCircleOutlined } from '@ant-design/icons';
import { useId, useState, type KeyboardEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

interface HelpTipProps {
  title: ReactNode;
  ariaLabel?: string;
  popoverTitle?: string;
  placement?: 'top' | 'bottom' | 'left' | 'right';
  /** Use outside a label; older callers also render the inline icon inside form labels. */
  interactive?: boolean;
}

function HelpButton({ title, ariaLabel, popoverTitle, placement }: HelpTipProps) {
  const { t } = useTranslation();
  const id = useId();
  const [open, setOpen] = useState(false);
  const dismiss = (event: KeyboardEvent) => {
    if (event.key !== 'Escape' || !open) return;
    event.preventDefault();
    event.stopPropagation();
    setOpen(false);
  };
  return <Popover title={popoverTitle} content={<div id={id} onKeyDown={dismiss}>{title}</div>}
    placement={placement} trigger="click" open={open} onOpenChange={setOpen}>
    <Button className="es-help-tip" size="small" type="text" htmlType="button"
      icon={<QuestionCircleOutlined aria-hidden />} aria-label={ariaLabel || popoverTitle || t('header.help')}
      aria-expanded={open} aria-controls={open ? id : undefined} aria-describedby={open ? id : undefined}
      onKeyDown={dismiss} />
  </Popover>;
}

/** Small inline help affordance: keeps the page readable while preserving the explanation. */
export default function HelpTip({ title, ariaLabel, popoverTitle, placement = 'top', interactive }: HelpTipProps) {
  if (interactive || popoverTitle) {
    return <HelpButton title={title} ariaLabel={ariaLabel} popoverTitle={popoverTitle} placement={placement} />;
  }
  return (
    <Tooltip title={title} placement={placement} trigger={['hover', 'focus', 'click']}>
      <QuestionCircleOutlined
        className="es-help-tip"
        aria-label={ariaLabel || 'Help'}
        role="img"
        tabIndex={0}
      />
    </Tooltip>
  );
}
