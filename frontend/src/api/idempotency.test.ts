import { expect, it } from 'vitest';
import { createIdempotencyKeys } from './idempotency';

it('reuses a pending key for the same submission and allocates a new key after success', () => {
  const keys = createIdempotencyKeys();
  const first = keys.keyFor('3');
  expect(keys.keyFor('3')).toBe(first);

  keys.complete(first);
  expect(keys.keyFor('3')).not.toBe(first);
});

it('isolates different payloads and ignores a completion for a superseded request', () => {
  const keys = createIdempotencyKeys();
  const first = keys.keyFor('3');
  const second = keys.keyFor('4');
  expect(second).not.toBe(first);

  keys.complete(first);
  expect(keys.keyFor('4')).toBe(second);
});
