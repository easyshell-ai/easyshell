import { useRef } from 'react';
import { useTranslation } from 'react-i18next';
import type { usePaneWidth } from './usePaneWidth';

export default function PaneDivider({ side, width, minWidth, maxWidth, initial, setWidth }: ReturnType<typeof usePaneWidth>) {
  const { t } = useTranslation();
  const drag = useRef<{ x: number; width: number } | null>(null);
  const direction = side === 'left' ? 1 : -1;
  return <div className={side === 'left' ? 'es-pane-divider' : 'workspace-resize-handle is-right'}
    role="separator" tabIndex={0} aria-orientation="vertical"
    aria-label={t(side === 'left' ? 'workspace.resizeSidebar' : 'workspace.resizeInfo')}
    aria-valuemin={minWidth} aria-valuemax={maxWidth} aria-valuenow={width}
    onPointerDown={event => {
      if (event.button !== 0 || !event.isPrimary) return;
      event.preventDefault();
      event.currentTarget.setPointerCapture(event.pointerId);
      drag.current = { x: event.clientX, width };
    }}
    onPointerMove={event => {
      if (drag.current && event.currentTarget.hasPointerCapture(event.pointerId)) {
        setWidth(drag.current.width + direction * (event.clientX - drag.current.x));
      }
    }}
    onLostPointerCapture={() => { drag.current = null; }}
    onDoubleClick={() => setWidth(initial)}
    onKeyDown={event => {
      const targets: Record<string, number> = {
        ArrowLeft: width - direction * 16, ArrowRight: width + direction * 16, Home: minWidth, End: maxWidth,
      };
      if (Object.hasOwn(targets, event.key)) {
        event.preventDefault();
        setWidth(targets[event.key]);
      }
    }} />;
}
