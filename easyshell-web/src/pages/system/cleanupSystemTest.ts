import { act, cleanup, fireEvent, waitFor } from '@testing-library/react';
import { message, Modal, notification } from 'antd';
import { expect } from 'vitest';

/** Finish AntD's external notification lifecycle before jsdom is disposed. */
export async function cleanupSystemTest(): Promise<void> {
  await act(async () => { cleanup(); Modal.destroyAll(); message.destroy(); notification.destroy(); });
  if (!document.querySelector('.ant-message-notice')) return;
  // jsdom has no CSS animation clock; complete the real leave transition.
  await waitFor(() => {
    const notices = [...document.querySelectorAll('.ant-message-notice')];
    expect(notices.every(notice => notice.classList.contains('ant-message-fade-leave-active'))).toBe(true);
  });
  await act(async () => {
    document.querySelectorAll('.ant-message-notice').forEach(notice => {
      fireEvent.animationEnd(notice);
      fireEvent.transitionEnd(notice);
    });
  });
  await waitFor(() => expect(document.querySelector('.ant-message-notice')).toBeNull());
}
