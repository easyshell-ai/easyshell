import { Drawer, type DrawerProps } from 'antd';
import './detail-drawer.css';

type DetailDrawerProps = Pick<DrawerProps, 'open' | 'onClose' | 'title' | 'children'>;

export default function DetailDrawer({ open, onClose, title, children }: DetailDrawerProps) {
  return <Drawer
    open={open}
    onClose={onClose}
    title={title}
    size="min(680px, 100vw)"
    destroyOnHidden
    closable={{ placement: 'end' }}
    classNames={{
      header: 'es-detail-header',
      title: 'es-detail-title',
      body: 'es-detail-body',
      close: 'es-detail-close',
    }}
  >
    <div className="es-detail-content">{children}</div>
  </Drawer>;
}
