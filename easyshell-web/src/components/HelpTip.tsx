import { InfoCircleOutlined } from '@ant-design/icons';
import { Tooltip } from 'antd';
import type { ReactNode } from 'react';

/** A question mark for optional context; keeps the page itself free of explanatory paragraphs. */
export default function HelpTip({ text, label }: { text: ReactNode; label?: string }) {
  return <Tooltip title={text}>
    <InfoCircleOutlined aria-label={label || 'Help'} tabIndex={0}
      style={{ marginInlineStart: 6, color: 'var(--es-color-text-tertiary)', cursor: 'help', fontSize: 13 }} />
  </Tooltip>;
}
