import { Tooltip } from 'antd';
import { QuestionCircleOutlined } from '@ant-design/icons';
import type { ReactNode } from 'react';

interface HelpTipProps {
  title: ReactNode;
  ariaLabel?: string;
  placement?: 'top' | 'bottom' | 'left' | 'right';
}

/** Small inline help affordance: keeps the page readable while preserving the explanation. */
export default function HelpTip({ title, ariaLabel, placement = 'top' }: HelpTipProps) {
  return (
    <Tooltip title={title} placement={placement}>
      <QuestionCircleOutlined
        className="es-help-tip"
        aria-label={ariaLabel || 'Help'}
        role="img"
        tabIndex={0}
      />
    </Tooltip>
  );
}
