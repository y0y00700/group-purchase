import { Navigate, Outlet, useLocation } from 'react-router';
import { RequestError } from '../status';
import { useMember, type Role } from './session';

export function RequireRole({ role }: { role: Role }) {
  const member = useMember();
  const location = useLocation();

  if (member.isPending) return <p role="status">로그인 상태를 확인하고 있습니다.</p>;
  if (member.isError) {
    return <RequestError error={member.error} retry={() => void member.refetch()} />;
  }
  if (member.data === null) {
    const next = location.pathname + location.search + location.hash;
    return <Navigate replace to={'/login?' + new URLSearchParams({ next }).toString()} />;
  }
  if (!member.data.roles.includes(role)) {
    return <section className="panel">
      <h1>접근 권한이 없습니다</h1>
      <p>이 화면에 필요한 권한을 확인해 주세요.</p>
    </section>;
  }
  return <Outlet />;
}
