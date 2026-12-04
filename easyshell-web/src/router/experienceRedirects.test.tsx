import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import { Outlet, RouterProvider, useLocation } from 'react-router-dom';

vi.mock('./SetupGate', () => ({ default: Outlet }));
vi.mock('../layouts/MainLayout', () => ({ default: Outlet }));
vi.mock('../pages/setup', () => ({ default: () => null }));
vi.mock('../pages/knowledge', () => ({
  default: function TestKnowledgePage() {
    const { search } = useLocation();
    return <div>Knowledge {search}</div>;
  },
}));

afterEach(() => {
  cleanup();
  window.history.replaceState(null, '', '/');
  vi.resetModules();
});

describe('Experience compatibility routes', () => {
  it.each(['/system/memory', '/system/sop'])('replaces %s with the Knowledge Experience section', async legacyPath => {
    window.history.replaceState(null, '', legacyPath);
    const { default: router } = await import('./index');
    try {
      render(<RouterProvider router={router} />);
      expect(await screen.findByText('Knowledge ?section=experience')).toBeTruthy();
      expect(window.location.pathname + window.location.search).toBe('/knowledge?section=experience');
      expect(router.state.historyAction).toBe('REPLACE');
    } finally {
      router.dispose();
    }
  });
});
