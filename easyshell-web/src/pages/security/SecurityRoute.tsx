import { useNavigate } from 'react-router-dom';
import SecurityPage from './SecurityPage';
import { securityFindingChatPath } from './securityNavigation';

/**
 * The security page is intentionally decoupled from the chat implementation. "Add to chat"
 * only navigates with a finding reference; the chat page prefills a draft and never sends it
 * automatically. The AI can then read the finding through the security tool.
 */
export default function SecurityRoute() {
  const navigate = useNavigate();
  return (
    <SecurityPage
      onAddToChat={(findingId, title) => {
        navigate(securityFindingChatPath(findingId, title));
      }}
    />
  );
}
