export class ApiProblem extends Error {
  constructor(
    public readonly status: number,
    public readonly code: string | undefined,
    public readonly requestId: string | null,
  ) {
    super(code ?? 'HTTP ' + status);
    this.name = 'ApiProblem';
  }
}

export async function readProblem(response: Response): Promise<ApiProblem> {
  // nginx and other intermediaries can send an HTML error without a problem body.
  const body: unknown = await response.json().catch(() => null);
  const code = body && typeof body === 'object' && 'code' in body && typeof body.code === 'string'
    ? body.code : undefined;
  return new ApiProblem(response.status, code, response.headers.get('X-Request-Id'));
}

const paymentBlockMessages = new Map([
  ['PAYMENT_WINDOW_CLOSED', '결제 가능 시간이 아닙니다. 참여 상태를 다시 확인해 주세요.'],
  ['PAYMENT_PROCESSING_DISABLED', '현재 결제 요청을 받을 수 없습니다.'],
  ['PAYMENT_ALREADY_APPLIED', '이미 승인된 결제가 있습니다. 최근 결제 결과를 확인해 주세요.'],
  ['PAYMENT_IN_PROGRESS', '이미 접수된 결제가 처리 중입니다. 최근 결제 결과를 확인해 주세요.'],
  ['PARTICIPATION_NOT_PAYABLE', '현재 참여 상태에서는 결제할 수 없습니다.'],
  ['PURCHASE_ALREADY_CONFIRMED', '이미 확정된 공동구매입니다.'],
  ['PAYMENT_CAPACITY_RESERVED', '현재 결제에 필요한 수량을 확보할 수 없습니다. 참여 상태를 다시 확인해 주세요.'],
]);

export function paymentBlockingMessage(code: string) {
  return paymentBlockMessages.get(code) ?? '현재 참여 상태에서는 결제할 수 없습니다.';
}

export function problemMessage(error: unknown): string {
  if (!(error instanceof ApiProblem)) return '서버에 연결할 수 없습니다. 잠시 후 다시 시도해 주세요.';
  if (error.status === 503 || error.status === 504) {
    return '처리 결과를 확인할 수 없습니다. 잠시 후 상태를 다시 조회해 주세요.';
  }
  switch (error.code) {
    case 'AUTHENTICATION_FAILED': return '아이디 또는 비밀번호를 확인해 주세요.';
    case 'CSRF_INVALID': return '요청 확인에 실패했습니다. 화면을 새로고침한 뒤 다시 시도해 주세요.';
    case 'BUYER_ROLE_REQUIRED': return '구매자 권한이 필요한 요청입니다.';
    case 'SELLER_ROLE_REQUIRED': return '판매자 권한이 필요한 요청입니다.';
    case 'IDEMPOTENCY_KEY_CONFLICT': return '이미 접수된 요청과 내용이 다릅니다. 현재 상태를 확인해 주세요.';
    case 'GROUP_PURCHASE_DRAFT_VERSION_MISMATCH': return '다른 곳에서 초안이 수정되었습니다. 상세에서 최신 초안을 확인해 주세요.';
    case 'GROUP_PURCHASE_NOT_READY': return '게시하려면 상품 정보와 판매 조건을 모두 입력해 주세요.';
    case 'GROUP_PURCHASE_NOT_DRAFT': return '초안 상태에서만 수정하거나 게시할 수 있습니다.';
    case 'GROUP_PURCHASE_DEADLINE_PASSED': return '최종 마감이 지났습니다. 마감을 수정한 뒤 게시해 주세요.';
    case 'RECRUITMENT_CLOSED': return '공동구매 모집이 종료되었습니다.';
    case 'RECRUITMENT_QUANTITY_EXCEEDED': return '신청 수량이 남은 모집 수량을 초과합니다.';
    case 'BUYER_PARTICIPATION_LIMIT_EXCEEDED': return '구매자별 참여 가능 수량을 초과했습니다.';
    case 'PARTICIPATION_ALREADY_CANCELLED': return '이미 취소된 참여입니다. 참여 상태를 다시 확인해 주세요.';
  }
  const paymentMessage = error.code && paymentBlockMessages.get(error.code);
  if (paymentMessage) return paymentMessage;
  switch (error.status) {
    case 400: return '입력값을 확인해 주세요.';
    case 401: return '로그인이 필요합니다.';
    case 403: return '이 요청을 할 권한이 없습니다.';
    case 404: return '요청한 정보를 찾을 수 없습니다.';
    case 409: return '현재 상태에서는 요청을 처리할 수 없습니다. 정보를 다시 조회해 주세요.';
    case 422: return '요청을 처리할 수 없습니다. 입력값과 현재 상태를 확인해 주세요.';
    default: return '요청을 처리하는 중 문제가 발생했습니다. 잠시 후 다시 시도해 주세요.';
  }
}
