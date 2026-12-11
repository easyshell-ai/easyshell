import { useContext, useEffect } from 'react';
import { UNSAFE_DataRouterContext, useBlocker } from 'react-router-dom';
import { Modal } from 'antd';
import { useTranslation } from 'react-i18next';

function RouterGuard({ dirty }: { dirty: boolean }) {
  const { t } = useTranslation();
  const blocker = useBlocker(dirty);
  const [modal, contextHolder] = Modal.useModal();
  useEffect(() => {
    if (blocker.state !== 'blocked') return;
    const dialog = modal.confirm({ title: t('script.unsavedTitle'), content: t('script.unsavedBody'),
      okText: t('script.discard'), cancelText: t('common.cancel'), onOk: () => blocker.proceed(), onCancel: () => blocker.reset() });
    return () => dialog.destroy();
  }, [blocker, modal, t]);
  return contextHolder;
}

/** MemoryRouter tests can omit the data-router adapter; production uses createBrowserRouter. */
export default function DraftNavigationGuard({ dirty }: { dirty: boolean }) {
  const dataRouter = useContext(UNSAFE_DataRouterContext);
  useEffect(() => {
    if (!dirty) return;
    const beforeUnload = (event: BeforeUnloadEvent) => { event.preventDefault(); event.returnValue = ''; };
    window.addEventListener('beforeunload', beforeUnload);
    return () => window.removeEventListener('beforeunload', beforeUnload);
  }, [dirty]);
  return dataRouter ? <RouterGuard dirty={dirty} /> : null;
}
