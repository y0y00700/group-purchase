export function createIdempotencyKeys() {
  let pending: { action: string; key: string } | undefined;

  return {
    keyFor(action: string) {
      if (pending?.action !== action) pending = { action, key: crypto.randomUUID() };
      return pending.key;
    },
    complete(key: string) {
      if (pending?.key === key) pending = undefined;
    },
  };
}
