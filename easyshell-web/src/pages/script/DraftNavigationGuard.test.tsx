import { afterEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { createMemoryRouter, Link, RouterProvider } from 'react-router-dom';
import DraftNavigationGuard from './DraftNavigationGuard';
import { Modal } from 'antd';
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
afterEach(async () => {
  cleanup();
  await act(async () => { Modal.destroyAll(); await new Promise(resolve => setTimeout(resolve, 350)); });
  document.querySelectorAll('.ant-modal-root').forEach(element => element.parentElement?.remove());
});
function setup() {
  const router = createMemoryRouter([
    { path: '/draft', element: <><DraftNavigationGuard dirty /><div>Draft retained</div><Link to="/other">Sidebar destination</Link></> },
    { path: '/other', element: <div>Other page</div> },
  ], { initialEntries: ['/other', '/draft'] });
  render(<RouterProvider router={router} />);
  return router;
}
it('blocks SPA links, cancel stays and discard leaves through the real data router', async () => {
  const router = setup();
  fireEvent.click(screen.getByRole('link', { name: 'Sidebar destination' }));
  fireEvent.click(await screen.findByRole('button', { name: 'common.cancel' }));
  expect(router.state.location.pathname).toBe('/draft');
  fireEvent.click(screen.getByRole('link', { name: 'Sidebar destination' }));
  fireEvent.click((await screen.findAllByRole('button', { name: 'script.discard' })).at(-1)!);
  await waitFor(() => expect(router.state.location.pathname).toBe('/other'));
});
it('blocks browser Back until the user confirms', async () => {
  const router = setup();
  await act(async () => { await router.navigate(-1); });
  fireEvent.click(await screen.findByRole('button', { name: 'common.cancel' }));
  expect(router.state.location.pathname).toBe('/draft');
  await act(async () => { await router.navigate(-1); });
  fireEvent.click((await screen.findAllByRole('button', { name: 'script.discard' })).at(-1)!);
  await waitFor(() => expect(router.state.location.pathname).toBe('/other'));
});
