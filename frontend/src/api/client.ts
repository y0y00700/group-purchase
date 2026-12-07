import { ApiProblem, readProblem } from './problem';

type ApiPath = `/api/${string}`;
type Options = {
  method?: 'GET' | 'POST' | 'PUT';
  body?: unknown;
  signal?: AbortSignal;
  idempotencyKey?: string;
  clearSessionOn401?: boolean;
};
type Csrf = { token: string; headerName: 'X-CSRF-TOKEN' };

export function createApiClient(onUnauthenticated: () => void, fetchApi: typeof fetch = globalThis.fetch) {
  let generation = 0;
  let csrf: Csrf | undefined;
  let loadingCsrf: Promise<Csrf> | undefined;

  function resetCsrf() {
    generation += 1;
    csrf = undefined;
    loadingCsrf = undefined;
  }

  function currentCsrf() {
    if (csrf) return Promise.resolve(csrf);
    if (loadingCsrf) return loadingCsrf;
    const currentGeneration = generation;
    loadingCsrf = (async () => {
      try {
        const response = await fetchApi('/api/auth/csrf', {
          credentials: 'same-origin',
          redirect: 'error',
          headers: { Accept: 'application/json' },
        });
        if (!response.ok) throw await readProblem(response);
        const fresh: Csrf = await response.json();
        if (fresh.headerName !== 'X-CSRF-TOKEN' || typeof fresh.token !== 'string' || !fresh.token) {
          throw new Error('Invalid CSRF response');
        }
        if (generation === currentGeneration) csrf = fresh;
        return fresh;
      } finally {
        if (generation === currentGeneration) loadingCsrf = undefined;
      }
    })();
    return loadingCsrf;
  }

  function checkSession(currentGeneration: number) {
    if (currentGeneration !== generation) {
      throw new ApiProblem(401, 'UNAUTHENTICATED', null);
    }
  }

  async function request<T>(path: ApiPath, options: Options = {}): Promise<T> {
    const { method = 'GET', signal, body, idempotencyKey, clearSessionOn401 = true } = options;
    const headers = new Headers({ Accept: 'application/json' });
    const payload = body === undefined ? undefined : JSON.stringify(body);
    if (payload !== undefined) headers.set('Content-Type', 'application/json');
    if (idempotencyKey) headers.set('Idempotency-Key', idempotencyKey);
    const currentGeneration = generation;

    const send = (token?: Csrf) => {
      signal?.throwIfAborted();
      checkSession(currentGeneration);
      if (token) headers.set(token.headerName, token.token);
      return fetchApi(path, {
        method, headers, signal, body: payload, credentials: 'same-origin', redirect: 'error',
      });
    };

    let response: Response;
    if (method === 'GET') {
      response = await send();
    } else {
      const token = await currentCsrf();
      response = await send(token);
      if (response.status === 403) {
        const problem = await readProblem(response);
        if (problem.code !== 'CSRF_INVALID') throw problem;
        checkSession(currentGeneration);
        if (csrf === token) csrf = undefined;
        response = await send(await currentCsrf());
      }
    }

    if (!response.ok) {
      const problem = await readProblem(response);
      if (problem.status === 401 && clearSessionOn401 && currentGeneration === generation) {
        resetCsrf();
        onUnauthenticated();
      }
      throw problem;
    }
    return response.status === 204 ? undefined as T : response.json() as Promise<T>;
  }

  return { request, resetCsrf };
}
