import { QueryClient } from '@tanstack/react-query';
import { expect, it, vi } from 'vitest';
import { createSession, loginDestination } from './session';

it('rotates the CSRF seed and clears the private cache across login and logout', async () => {
  const cache = new QueryClient();
  const member = { memberId: 'seller-1', roles: ['SELLER'] };
  const tokens: (string | null)[] = [];
  let seeds = 0;
  const fetchApi = vi.fn<typeof fetch>(async (path, options) => {
    if (path === '/api/auth/csrf') {
      return Response.json({ token: 'token-' + ++seeds, headerName: 'X-CSRF-TOKEN' });
    }
    tokens.push(new Headers(options?.headers).get('X-CSRF-TOKEN'));
    return path === '/api/auth/login' ? Response.json(member) : new Response(null, { status: 204 });
  });
  const session = createSession(cache, fetchApi);
  cache.setQueryData(['private', 'previous-member'], [{ id: 'draft-1' }]);

  await session.login({ loginId: 'seller', password: 'fixture-only' });
  expect(cache.getQueryData(['session', 'member'])).toEqual(member);
  expect(cache.getQueryData(['private', 'previous-member'])).toBeUndefined();
  cache.setQueryData(['private', 'seller-1'], [{ id: 'draft-2' }]);

  await session.logout();
  expect(cache.getQueryData(['session', 'member'])).toBeNull();
  expect(cache.getQueryData(['private', 'seller-1'])).toBeUndefined();
  expect(tokens).toEqual(['token-1', 'token-2']);
});

it('keeps the sign-in destination within the app', () => {
  expect(loginDestination('/group-purchases/abc?tab=info#details')).toBe('/group-purchases/abc?tab=info#details');
  expect(loginDestination('///')).toBe('/');
  expect(loginDestination('//external.example/path')).toBe('/');
  expect(loginDestination('/\\external.example/path')).toBe('/');
  expect(loginDestination('/login?next=/login')).toBe('/');
});
