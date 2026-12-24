import { act, cleanup, fireEvent, render, renderHook, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider, Modal } from 'antd';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import type { PropsWithChildren } from 'react';
import { afterEach, expect, it, vi } from 'vitest';
import en from '../../i18n/locales/en-US.json';
import FormModal from './FormModal';
import { useDraftClose } from './useDraftClose';

const i18n = createInstance();
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: en } } });

function Providers({ children }: PropsWithChildren) {
  return (
    <I18nextProvider i18n={i18n}>
      <ConfigProvider theme={{ token: { motion: false } }}>{children}</ConfigProvider>
    </I18nextProvider>
  );
}

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

function clickMask() {
  const maskTarget = screen.getByRole('dialog').parentElement!;
  fireEvent.mouseDown(maskTarget);
  fireEvent.click(maskTarget);
}

it('preserves native buttons, width overrides and clean dismissal events', () => {
  const onCancel = vi.fn();
  const onOk = vi.fn();
  const { rerender } = render(
    <FormModal open className="editor" okText="Save" onOk={onOk} onCancel={onCancel} />,
    { wrapper: Providers },
  );
  const dialog = screen.getByRole('dialog');
  expect(dialog.classList.contains('editor')).toBe(true);
  expect(dialog.style.width).toBe('620px');
  fireEvent.click(screen.getByRole('button', { name: 'Save' }));
  expect(onOk).toHaveBeenCalledOnce();
  expect(onCancel).not.toHaveBeenCalled();
  clickMask();
  fireEvent.keyDown(window, { key: 'Escape' });
  expect(onCancel.mock.calls.map(([event]) => event.type)).toEqual(['click', 'keydown']);

  rerender(<FormModal open width={840} mask={{ closable: false }} keyboard={false} footer={null} onCancel={onCancel} />);
  expect(dialog.style.width).toBe('840px');
  expect(screen.queryByRole('button', { name: en.common.cancel })).toBeNull();
  clickMask();
  fireEvent.keyDown(window, { key: 'Escape' });
  expect(onCancel).toHaveBeenCalledTimes(2);
});

it.each(['busy', 'confirmLoading'] as const)('locks native actions while %s, then restores them', flag => {
  const onCancel = vi.fn();
  const onOk = vi.fn();
  const props = {
    open: true, onCancel, onOk, okText: 'Save', mask: { closable: true }, keyboard: true,
    cancelButtonProps: { disabled: false }, okButtonProps: { loading: false },
  };
  const { rerender } = render(<FormModal {...props} {...{ [flag]: true }} />, { wrapper: Providers });
  const cancel = screen.getByRole('button', { name: en.common.cancel });
  expect(cancel.hasAttribute('disabled')).toBe(true);
  expect(screen.queryByRole('button', { name: 'Close' })).toBeNull();
  fireEvent.click(cancel);
  fireEvent.click(screen.getByRole('button', { name: /Save/ }));
  fireEvent.keyDown(window, { key: 'Escape' });
  clickMask();
  expect(onCancel).not.toHaveBeenCalled();
  expect(onOk).not.toHaveBeenCalled();

  rerender(<FormModal {...props} />);
  fireEvent.click(screen.getByRole('button', { name: 'Close' }));
  expect(onCancel).toHaveBeenCalledOnce();
});

it('keeps a dirty editor on cancel, then discards only after confirmation', async () => {
  const onCancel = vi.fn();
  const onClose = vi.fn();
  render(
    <FormModal open dirty title="Editor" onCancel={onCancel} closable={{ onClose }}>
      <input defaultValue="Draft" />
    </FormModal>,
    { wrapper: Providers },
  );
  const editor = screen.getByRole('dialog', { name: 'Editor' });
  fireEvent.keyDown(window, { key: 'Escape' });
  const prompt = (await screen.findByText(en.script.unsavedBody)).closest<HTMLElement>('[role="dialog"]')!;
  expect(within(prompt).getByText(en.script.unsavedTitle, { selector: '.ant-modal-confirm-title' })).toBeTruthy();
  fireEvent.click(within(prompt).getByRole('button', { name: en.common.cancel }));
  await waitFor(() => expect(screen.queryByText(en.script.unsavedBody)).toBeNull());
  expect(within(editor).getByDisplayValue('Draft')).toBeTruthy();
  expect(onCancel).not.toHaveBeenCalled();
  expect(onClose).not.toHaveBeenCalled();

  const cancel = within(editor).getByRole('button', { name: en.common.cancel });
  fireEvent.click(cancel);
  fireEvent.click(await screen.findByRole('button', { name: en.script.discard }));
  expect(onCancel).toHaveBeenCalledOnce();
  expect(onCancel.mock.calls[0][0].target).toBe(cancel);
  expect(onClose).toHaveBeenCalledOnce();
});

it('rejects duplicate and late decisions across reopen, save and unmount in custom editors', () => {
  const confirm = vi.spyOn(Modal, 'confirm').mockImplementation(() => ({ destroy: vi.fn(), update: vi.fn() }));
  const onClose = vi.fn();
  const { result, rerender, unmount } = renderHook(
    ({ open, busy }) => useDraftClose(open, true, busy, onClose),
    { wrapper: Providers, initialProps: { open: true, busy: false } },
  );
  act(() => { result.current(); result.current(); });
  expect(confirm).toHaveBeenCalledOnce();
  rerender({ open: false, busy: false });
  expect(confirm.mock.results[0].value.destroy).toHaveBeenCalledOnce();
  rerender({ open: true, busy: false });
  act(() => result.current());
  confirm.mock.calls[0][0].onOk?.();
  confirm.mock.calls[0][0].afterClose?.();
  rerender({ open: true, busy: true });
  expect(confirm.mock.results[1].value.destroy).toHaveBeenCalledOnce();
  confirm.mock.calls[1][0].onOk?.();
  act(() => result.current());
  expect(confirm).toHaveBeenCalledTimes(2);
  rerender({ open: true, busy: false });
  act(() => result.current());
  unmount();
  confirm.mock.calls[2][0].onOk?.();
  expect(onClose).not.toHaveBeenCalled();
});
