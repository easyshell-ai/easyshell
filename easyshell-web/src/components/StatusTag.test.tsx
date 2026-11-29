import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import StatusTag from './StatusTag';
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
afterEach(cleanup);
describe('StatusTag distinct execution contracts', () => {
  it('renders task and job UNKNOWN as unresolved warnings rather than success or pending', () => {
    const view = render(<><StatusTag type="task" value={7} /><StatusTag type="job" value={6} /></>);
    expect(screen.getAllByText('status.task.unknown')).toHaveLength(2);
    expect(view.container.querySelectorAll('.ant-tag-warning')).toHaveLength(2);
    expect(screen.queryByText('status.task.success')).toBeNull();
    expect(screen.queryByText('status.task.pending')).toBeNull();
  });
  it('renders unknown future codes as a readable unknown state', () => {
    render(<StatusTag type="job" value={99} />);
    expect(screen.getByText('common.unknown')).toBeTruthy();
    expect(screen.queryByText('99')).toBeNull();
  });
});
