import { describe, expect, it, vi } from 'vitest';
import { createApiClient } from './client';

const csrf = (token: string) => Response.json({ token, headerName: 'X-CSRF-TOKEN' });
const failure = (status: number, code: string) => Response.json({ code }, { status });

describe('API client', () => {
  it('renews an invalid CSRF token once and sends the same submitted payload and key', async () => {
    const writes: [string | null, string | null, BodyInit | null | undefined][] = [];
    let seeds = 0;
    const fetchApi = vi.fn<typeof fetch>(async (path, options) => {
      if (path === '/api/auth/csrf') return csrf('token-' + ++seeds);
      const headers = new Headers(options?.headers);
      writes.push([headers.get('X-CSRF-TOKEN'), headers.get('Idempotency-Key'), options?.body]);
      return seeds === 1 ? failure(403, 'CSRF_INVALID') : Response.json({ id: 'accepted' });
    });
    const api = createApiClient(vi.fn(), fetchApi);

    await expect(api.request('/api/group-purchases', {
      method: 'POST', body: { quantity: 2 }, idempotencyKey: 'submission-1',
    })).resolves.toEqual({ id: 'accepted' });
    expect(writes).toEqual([
      ['token-1', 'submission-1', '{"quantity":2}'],
      ['token-2', 'submission-1', '{"quantity":2}'],
    ]);
    expect(fetchApi).toHaveBeenCalledTimes(4);
  });

  it.each([
    ['SELLER_ROLE_REQUIRED', 2],
    ['CSRF_INVALID', 4],
  ])('stops after the allowed attempts for %s', async (code, calls) => {
    const fetchApi = vi.fn<typeof fetch>(async (path) => path === '/api/auth/csrf'
      ? csrf('seed') : failure(403, code));
    const api = createApiClient(vi.fn(), fetchApi);
    await expect(api.request('/api/group-purchases', {
      method: 'POST',
    })).rejects.toMatchObject({ status: 403, code });
    expect(fetchApi).toHaveBeenCalledTimes(calls);
  });

  it('signals an expired session on a protected request', async () => {
    const unauthenticated = vi.fn();
    const fetchApi = vi.fn<typeof fetch>().mockResolvedValue(failure(401, 'UNAUTHENTICATED'));
    const api = createApiClient(unauthenticated, fetchApi);
    await expect(api.request('/api/group-purchases/mine')).rejects.toMatchObject({ status: 401 });
    expect(unauthenticated).toHaveBeenCalledOnce();
  });
});
