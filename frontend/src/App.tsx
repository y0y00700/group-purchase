import { Link, Outlet, Route, Routes, useLocation, useNavigate } from 'react-router';
import { LoginPage } from './auth/LoginPage';
import { RequireRole } from './auth/RequireRole';
import { useLogout, useMember } from './auth/session';
import { ParticipationDetailPage, ParticipationListPage } from './participation/ParticipationPages';
import { PaymentAttemptPage } from './payment/PaymentAttemptPage';
import { PurchaseDetailPage, PurchaseList } from './purchase/PublicPages';
import { SellerPurchaseForm } from './seller/SellerPurchaseForm';
import { SellerPurchaseDetailPage, SellerPurchaseEditPage, SellerPurchaseListPage } from './seller/SellerPurchasePages';
import { sellerPurchasesPath } from './seller/sellerApi';
import { RequestError } from './status';

const roleLabels = { BUYER: '구매자', SELLER: '판매자', OPERATOR: '운영자' };

function Layout() {
  const member = useMember();
  const logout = useLogout();
  const location = useLocation();
  const navigate = useNavigate();

  async function endSession() {
    try {
      await logout.mutateAsync();
      void navigate('/', { replace: true });
    } catch {
      // Keep the current screen available so the user can retry.
    }
  }

  return <>
    <a className="skip-link" href="#content">본문으로 이동</a>
    <header className="site-header">
      <div className="container header-content">
        <Link className="brand" to="/">공동구매</Link>
        <nav aria-label="계정">
          {member.data ? <>
            {member.data.roles.includes('BUYER') && <Link className="account-link" to="/me/participations">내 참여</Link>}
            {member.data.roles.includes('SELLER') && <Link className="account-link" to={sellerPurchasesPath}>내 공동구매</Link>}
            <span className="role-label">{member.data.roles.map((role) => roleLabels[role]).join(' · ')}</span>
            <button className="button" onClick={() => void endSession()} disabled={logout.isPending}>
              {logout.isPending ? '로그아웃 중…' : '로그아웃'}
            </button>
          </> : !member.isPending && location.pathname !== '/login' && <Link className="button" to="/login">로그인</Link>}
        </nav>
      </div>
    </header>
    <main className="container content" id="content" tabIndex={-1}>
      {member.isError && <RequestError error={member.error} retry={() => void member.refetch()} />}
      {logout.isError && <RequestError error={logout.error} />}
      <Outlet />
    </main>
  </>;
}

export function App() {
  return <Routes>
    <Route element={<Layout />}>
      <Route index element={<PurchaseList />} />
      <Route path="login" element={<LoginPage />} />
      <Route path="group-purchases/:id" element={<PurchaseDetailPage />} />
      <Route element={<RequireRole role="BUYER" />}>
        <Route path="me/participations" element={<ParticipationListPage />} />
        <Route path="me/participations/:id" element={<ParticipationDetailPage />} />
        <Route path="me/payment-attempts/:id" element={<PaymentAttemptPage />} />
      </Route>
      <Route element={<RequireRole role="SELLER" />}>
        <Route path="seller/group-purchases" element={<SellerPurchaseListPage />} />
        <Route path="seller/group-purchases/new" element={<SellerPurchaseForm />} />
        <Route path="seller/group-purchases/:id" element={<SellerPurchaseDetailPage />} />
        <Route path="seller/group-purchases/:id/edit" element={<SellerPurchaseEditPage />} />
      </Route>
      <Route path="*" element={<section className="panel">
        <h1>페이지를 찾을 수 없습니다</h1>
        <Link to="/">공동구매 목록</Link>
      </section>} />
    </Route>
  </Routes>;
}
