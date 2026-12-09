import { Button, Popover, Tooltip } from 'antd';
import { QuestionCircleOutlined } from '@ant-design/icons';
import type { ReactNode } from 'react';

interface HelpTipProps {
  title: ReactNode;
  ariaLabel?: string;
  popoverTitle?: string;
  placement?: 'top' | 'bottom' | 'left' | 'right';
}

/** Small inline help affordance: keeps the page readable while preserving the explanation. */
export default function HelpTip({ title, ariaLabel, popoverTitle, placement = 'top' }: HelpTipProps) {
  if (popoverTitle) {
    return (
      <Popover title={popoverTitle} content={title} placement={placement} trigger="click">
        <Button size="small" type="text" icon={<QuestionCircleOutlined aria-hidden />} aria-label={ariaLabel || popoverTitle} />
      </Popover>
    );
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
