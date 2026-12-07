import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router';
import { expect, it } from 'vitest';
import { RequireRole } from './RequireRole';
import type { Member } from './session';

function SignInTarget() {
  return <h1>{useLocation().search}</h1>;
}

function renderSellerPage(member: Member | null) {
  const cache = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity } } });
  cache.setQueryData(['session', 'member'], member);
  render(<QueryClientProvider client={cache}>
    <MemoryRouter initialEntries={['/seller?tab=drafts']} >
      <Routes>
        <Route path="/login" element={<SignInTarget />} />
        <Route element={<RequireRole role="SELLER" />}>
          <Route path="/seller" element={<h1>내 공동구매</h1>} />
        </Route>
      </Routes>
    </MemoryRouter>
  </QueryClientProvider>);
}

it('redirects a signed-out visitor and preserves the requested screen', async () => {
  renderSellerPage(null);
  expect(await screen.findByRole('heading')).toHaveTextContent('?next=%2Fseller%3Ftab%3Ddrafts');
});

it('displays a role error for a buyer', () => {
  renderSellerPage({ memberId: 'buyer-1', roles: ['BUYER'] });
  expect(screen.getByRole('heading', { name: '접근 권한이 없습니다' })).toBeInTheDocument();
  expect(screen.queryByRole('heading', { name: '내 공동구매' })).not.toBeInTheDocument();
});

it('renders the seller outlet for a seller', () => {
  renderSellerPage({ memberId: 'seller-1', roles: ['SELLER'] });
  expect(screen.getByRole('heading', { name: '내 공동구매' })).toBeInTheDocument();
});
