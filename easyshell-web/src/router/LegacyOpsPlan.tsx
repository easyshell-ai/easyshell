import { Navigate, useLocation } from 'react-router-dom';
import { OPS_PLANS_PATH } from './paths';

export default function LegacyOpsPlan() {
  const { pathname, search, hash } = useLocation();
  return <Navigate to={{ pathname: pathname.replace(/^\/ai\/inspection/i, OPS_PLANS_PATH), search, hash }} replace />;
}
