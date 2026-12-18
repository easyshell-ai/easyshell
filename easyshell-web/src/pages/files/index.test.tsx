import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter, Route, Routes, Link } from 'react-router-dom';
import { afterEach, expect, it, vi } from 'vitest';
import { getHostDetail } from '../../api/host';
import FileManagerPage from './index';

vi.mock('../../api/host', () => ({ getHostDetail: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../layouts/PageShell', () => ({ default: ({ children }: { children: React.ReactNode }) => children }));
vi.mock('../terminal/components/FileManager', () => ({ default: ({ agentId }: { agentId: string }) => <div>files:{agentId}</div> }));
vi.mock('../terminal/components/BatchUploadModal', () => ({ default: () => null }));
afterEach(cleanup);

it('aborts the previous host lookup and rejects a different stored spelling on the next route', async () => {
  type Response = Awaited<ReturnType<typeof getHostDetail>>;
  let release!: (response: Response) => void;
  vi.mocked(getHostDetail).mockReturnValueOnce(new Promise(done => { release = done; }))
    .mockResolvedValueOnce({ code: 200, data: { id: 'Other', status: 1 } } as Response);
  render(<MemoryRouter initialEntries={['/files/first']}>
    <Link to="/files/other">next</Link>
    <Routes><Route path="/files/:agentId" element={<FileManagerPage />} /></Routes>
  </MemoryRouter>);
  const first = vi.mocked(getHostDetail).mock.calls[0][1];
  fireEvent.click(screen.getByText('next'));
  expect(first?.aborted).toBe(true);
  await act(async () => release({ code: 200, data: { id: 'first', status: 1 } } as Response));
  expect(await screen.findByText('hostDetail.notFound')).toBeTruthy();
  expect(screen.queryByText(/^files:/)).toBeNull();
});
