import { expect, it } from 'vitest';
import { ApiProblem, paymentBlockingMessage, problemMessage, readProblem } from './problem';

it('keeps the request ID and maps the deployed idempotency conflict code', async () => {
  const problem = await readProblem(Response.json({ code: 'IDEMPOTENCY_KEY_CONFLICT' }, {
    status: 409, headers: { 'X-Request-Id': 'req-409' },
  }));
  expect(problem.requestId).toBe('req-409');
  expect(problemMessage(problem)).toContain('이미 접수된 요청');
});

it.each([503, 504])('reports %d as unconfirmed even for a proxy HTML response', async (status) => {
  const problem = await readProblem(new Response('<h1>Upstream error</h1>', { status }));
  expect(problem.status).toBe(status);
  expect(problemMessage(problem)).toContain('처리 결과를 확인할 수 없습니다');
});

it('shows the same payment restriction in detail state and a rejected payment request', () => {
  const code = 'PAYMENT_WINDOW_CLOSED';
  const message = paymentBlockingMessage(code);
  expect(message).toContain('결제 가능 시간');
  expect(problemMessage(new ApiProblem(409, code, 'req-payment'))).toBe(message);
  expect(problemMessage(new ApiProblem(422, 'RECRUITMENT_QUANTITY_EXCEEDED', null))).toContain('남은 모집 수량');
});
