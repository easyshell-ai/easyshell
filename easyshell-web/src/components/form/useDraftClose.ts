import { useCallback, useLayoutEffect, useRef } from 'react';
import { Modal } from 'antd';
import { useTranslation } from 'react-i18next';
import './FormModal.css';

export function useGuardedClose<Args extends unknown[]>(
  open: boolean,
  dirty: boolean,
  busy: boolean,
  onClose: (...args: Args) => void,
  confirm: typeof Modal.confirm,
) {
  const { t } = useTranslation();
  const close = useRef(onClose);
  const pending = useRef<ReturnType<typeof Modal.confirm> | null>(null);

  useLayoutEffect(() => { close.current = onClose; }, [onClose]);
  useLayoutEffect(() => () => {
    // Invalidate the decision before AntD starts its asynchronous leave transition.
    const dialog = pending.current;
    pending.current = null;
    dialog?.destroy();
  }, [open, dirty, busy]);

  return useCallback((...args: Args) => {
    if (!open || busy || pending.current) return;
    if (!dirty) {
      close.current(...args);
      return;
    }

    const clear = () => {
      if (pending.current === dialog) pending.current = null;
    };
    const dialog = confirm({
      className: 'es-form-discard',
      centered: true,
      title: t('script.unsavedTitle'),
      content: t('script.unsavedBody'),
      okText: t('script.discard'),
      cancelText: t('common.cancel'),
      okButtonProps: { danger: true },
      focusable: { autoFocusButton: 'cancel' },
      onOk: () => {
        if (pending.current !== dialog) return;
        clear();
        close.current(...args);
      },
      onCancel: clear,
      afterClose: clear,
    });
    pending.current = dialog;
  }, [open, dirty, busy, confirm, t]);
}

export function useDraftClose(open: boolean, dirty: boolean, busy: boolean, onClose: () => void): () => void {
  return useGuardedClose(open, dirty, busy, onClose, Modal.confirm);
}
