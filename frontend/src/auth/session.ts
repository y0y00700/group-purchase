import { QueryClient, useMutation, useQuery } from '@tanstack/react-query';
import { createApiClient } from '../api/client';
import { ApiProblem } from '../api/problem';

export type Role = 'BUYER' | 'SELLER' | 'OPERATOR';
export type Member = { memberId: string; roles: Role[] };
type Credentials = { loginId: string; password: string };

export const queryClient = new QueryClient({
  defaultOptions: { queries: { retry: false, staleTime: 15_000 } },
});
const memberKey = ['session', 'member'] as const;
const privateKey = ['private'] as const;

export function createSession(cache: QueryClient, fetchApi?: typeof fetch) {
  function setMember(member: Member | null) {
    void cache.cancelQueries({ queryKey: memberKey });
    cache.removeQueries({ queryKey: privateKey });
    cache.setQueryData(memberKey, member);
  }

  const api = createApiClient(() => setMember(null), fetchApi);

  async function current(signal: AbortSignal): Promise<Member | null> {
    try {
      return await api.request<Member>('/api/members/me', { signal, clearSessionOn401: false });
    } catch (error) {
      signal.throwIfAborted();
      if (error instanceof ApiProblem && error.status === 401) {
        api.resetCsrf();
        cache.removeQueries({ queryKey: privateKey });
        return null;
      }
      throw error;
    }
  }

  async function login(credentials: Credentials) {
    const member = await api.request<Member>('/api/auth/login', {
      method: 'POST', body: credentials, clearSessionOn401: false,
    });
    api.resetCsrf();
    setMember(member);
    void cache.invalidateQueries({ queryKey: memberKey });
    return member;
  }

  async function logout() {
    try {
      await api.request<void>('/api/auth/logout', { method: 'POST' });
    } catch (error) {
      if (!(error instanceof ApiProblem) || error.status !== 401) throw error;
    }
    api.resetCsrf();
    setMember(null);
  }

  return { api, current, login, logout };
}

const session = createSession(queryClient);
export const api = session.api;

export function useMember() {
  return useQuery({
    queryKey: memberKey,
    queryFn: ({ signal }) => session.current(signal),
  });
}

export function useLogin() {
  return useMutation({ mutationFn: session.login, gcTime: 0 });
}

export function useLogout() {
  return useMutation({ mutationFn: session.logout });
}

export function loginDestination(value: string | null): string {
  // Restrict the post-login destination to a path on this application.
  if (!value?.startsWith('/') || value.startsWith('//')) return '/';
  const origin = 'https://same-origin.invalid';
  const destination = URL.parse(value, origin);
  return destination?.origin === origin && destination.pathname !== '/login'
    ? destination.pathname + destination.search + destination.hash
    : '/';
}
