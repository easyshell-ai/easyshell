import { render } from '@testing-library/react';
import { getSessionEpoch } from '../../api/request';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';

export function renderWorkflow(element: React.ReactElement) {
  return render(element, { wrapper: ({ children }) => (
    <VerifiedSessionContext.Provider value={{ userId: 1, epoch: getSessionEpoch() }}>
      {children}
    </VerifiedSessionContext.Provider>
  ) });
}
