import { Modal, type ModalProps } from 'antd';
import { useGuardedClose } from './useDraftClose';

export interface FormModalProps extends ModalProps {
  busy?: boolean;
  dirty?: boolean;
}

export default function FormModal({
  open = false, dirty = false, busy = false, confirmLoading = false,
  width = 620, centered = true, className, mask, keyboard, closable,
  cancelButtonProps, okButtonProps, onCancel, onOk, ...props
}: FormModalProps) {
  const [modal, holder] = Modal.useModal();
  const locked = busy || confirmLoading;
  const maskConfig = typeof mask === 'boolean' ? { enabled: mask } : mask;
  // AntD also calls closable.onClose on both footer actions, independently of onCancel.
  const { onClose, ...closeConfig } = typeof closable === 'object' && closable ? closable : {};
  const cancel: NonNullable<ModalProps['onCancel']> = event => {
    onCancel?.(event);
    onClose?.();
  };
  const requestClose = useGuardedClose(open, dirty, locked, cancel, modal.confirm);

  return (
    <>
      <Modal
        {...props}
        open={open}
        centered={centered}
        width={width}
        className={['es-form-dialog', className].filter(Boolean).join(' ')}
        confirmLoading={locked}
        okButtonProps={locked ? { ...okButtonProps, loading: true } : okButtonProps}
        cancelButtonProps={locked ? { ...cancelButtonProps, disabled: true } : cancelButtonProps}
        keyboard={locked ? false : keyboard}
        mask={locked ? { ...maskConfig, closable: false } : mask}
        closable={locked ? false : onClose ? closeConfig : closable}
        onCancel={requestClose}
        onOk={event => {
          if (locked) return;
          onOk?.(event);
          onClose?.();
        }}
      />
      {holder}
    </>
  );
}
