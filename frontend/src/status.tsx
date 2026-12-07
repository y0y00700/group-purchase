import { ApiProblem, problemMessage } from './api/problem';

export function RequestError({ error, retry }: { error: unknown; retry?: () => void }) {
  const requestId = error instanceof ApiProblem ? error.requestId : null;
  return <div className="request-error" role="alert">
    <p>{problemMessage(error)}</p>
    {requestId && <p className="request-id">요청 ID <code>{requestId}</code></p>}
    {retry && <button className="button" onClick={retry}>다시 시도</button>}
  </div>;
}
