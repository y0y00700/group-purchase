import { randomUUID } from 'node:crypto';
import { expect, test, type APIRequestContext, type Page } from '@playwright/test';

type Credentials = { loginId: string; password: string };
type Accounts = { seller: Credentials; buyers: Credentials[] };
const sellerPath = '/seller/group-purchases';

async function login(page: Page, credentials: Credentials) {
  await page.getByLabel('아이디').fill(credentials.loginId);
  await page.getByLabel('비밀번호').fill(credentials.password);
  await page.getByRole('button', { name: '로그인', exact: true }).click();
}

async function csrf(request: APIRequestContext) {
  const response = await request.get('/api/auth/csrf');
  expect(response.status()).toBe(200);
  const { token } = await response.json() as { token: string };
  return token;
}

async function seedParticipation(request: APIRequestContext, credentials: Credentials, purchase: string) {
  const loginResponse = await request.post('/api/auth/login', {
    headers: { 'X-CSRF-TOKEN': await csrf(request) },
    data: credentials,
  });
  expect(loginResponse.status()).toBe(200);

  const response = await request.post(`/api/group-purchases/${purchase}/participations`, {
    headers: { 'X-CSRF-TOKEN': await csrf(request), 'Idempotency-Key': randomUUID() },
    data: { quantity: 1 },
  });
  expect(response.status()).toBe(201);
}

test('seller publishes a revised draft and buyer receives an approved payment', async ({ page, browser, playwright, baseURL }) => {
  const { FRONTEND_E2E_ACCOUNTS } = process.env;
  if (!FRONTEND_E2E_ACCOUNTS) throw new Error('Run python scripts/check-frontend-e2e.py to prepare the local accounts.');
  const { seller, buyers } = JSON.parse(FRONTEND_E2E_ACCOUNTS) as Accounts;
  const product = `Playwright 공동구매 ${randomUUID().slice(0, 8)}`;
  const description = '판매자 등록부터 구매자 결제까지 확인합니다.';
  const utcDeadline = new Date(Math.floor(Date.now() / 60_000) * 60_000 + 2 * 24 * 60 * 60 * 1_000);
  const kstInput = new Date(utcDeadline.getTime() + 9 * 60 * 60 * 1_000).toISOString().slice(0, 16);

  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto(sellerPath);
  await expect(page.getByRole('heading', { name: '로그인' })).toBeVisible();
  await login(page, seller);
  await expect(page.getByRole('heading', { name: '내 공동구매' })).toBeVisible();
  await page.getByRole('link', { name: '공동구매 등록' }).click();

  const registerKeys: string[] = [];
  await page.route('**/api/group-purchases', async (route) => {
    if (route.request().method() !== 'POST') {
      await route.continue();
      return;
    }
    const headers = route.request().headers();
    registerKeys.push(headers['idempotency-key']);
    if (registerKeys.length === 1) {
      const rejected = await route.fetch({ headers: { ...headers, 'x-csrf-token': 'expired' } });
      expect(rejected.status()).toBe(403);
      expect((await rejected.json()).code).toBe('CSRF_INVALID');
      await route.fulfill({ response: rejected });
      return;
    }
    await route.continue();
  });

  const createdResponse = page.waitForResponse((response) =>
    response.url().endsWith('/api/group-purchases') && response.request().method() === 'POST' && response.status() === 201);
  await page.getByRole('button', { name: '초안 저장' }).click();
  const { id } = await (await createdResponse).json() as { id: string };
  expect(registerKeys).toHaveLength(2);
  expect(registerKeys[0]).toBeTruthy();
  expect(registerKeys[1]).toBe(registerKeys[0]);
  await page.unroute('**/api/group-purchases');
  await expect(page.getByRole('heading', { name: '제목 없는 초안' })).toBeVisible();

  await page.getByRole('button', { name: '공동구매 게시' }).click();
  await expect(page.getByRole('alert')).toContainText('게시하려면 상품 정보와 판매 조건을 모두 입력해 주세요.');
  await expect(page.getByRole('link', { name: '공개 상품 보기' })).toHaveCount(0);

  await page.getByRole('link', { name: '초안 수정' }).click();
  await expect(page.getByRole('heading', { name: '상품 초안 수정' })).toBeVisible();
  const competingEdit = await page.request.put(`/api/group-purchases/${id}`, {
    headers: { 'X-CSRF-TOKEN': await csrf(page.request), 'Idempotency-Key': randomUUID() },
    data: {
      draftVersion: 1, productName: '다른 탭에서 저장한 초안', productDescription: null,
      unitPrice: null, baseQuantity: null, finalDeadline: null,
    },
  });
  expect(competingEdit.status()).toBe(200);

  await page.getByLabel('상품명').fill(product);
  await page.getByRole('button', { name: '초안 저장' }).click();
  await expect(page.getByRole('alert')).toContainText('다른 곳에서 초안이 수정되었습니다.');
  await expect(page.getByLabel('상품명')).toHaveValue(product);
  await expect(page.getByRole('alert')).toContainText('요청 ID');

  await page.getByRole('link', { name: '돌아가기' }).click();
  await page.getByRole('link', { name: '초안 수정' }).click();
  await expect(page.getByLabel('상품명')).toHaveValue('다른 탭에서 저장한 초안');
  await page.getByLabel('상품명').fill(product);
  await page.getByLabel('상품 설명').fill(description);
  await page.getByLabel('개당 가격 (원)').fill('1200');
  await page.getByLabel('기준 수량 (개)').fill('10');
  await page.getByLabel('최종 마감 (KST)').fill(kstInput);
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(390);
  await page.getByRole('button', { name: '초안 저장' }).click();
  await expect(page.getByRole('heading', { name: product })).toBeVisible();
  await expect(page.getByText('예상 모집 목표')).toBeVisible();
  await expect(page.getByText('12개', { exact: true })).toBeVisible();

  await page.getByRole('button', { name: '공동구매 게시' }).click();
  await expect(page.getByRole('link', { name: '공개 상품 보기' })).toBeVisible();
  await expect(page.getByRole('link', { name: '초안 수정' })).toHaveCount(0);
  await page.getByRole('link', { name: '← 내 공동구매' }).click();
  await expect(page.getByRole('link', { name: product })).toBeVisible();

  for (const credentials of buyers.slice(1)) {
    const request = await playwright.request.newContext({ baseURL });
    try {
      await seedParticipation(request, credentials, id);
    } finally {
      await request.dispose();
    }
  }

  const buyerContext = await browser.newContext({ baseURL });
  try {
    const buyer = await buyerContext.newPage();
    await buyer.goto(`/group-purchases/${id}`);
    await expect(buyer.getByRole('heading', { name: product })).toBeVisible();
    const publicPurchase = await buyer.request.get(`/api/group-purchases/${id}`);
    expect(publicPurchase.status()).toBe(200);
    expect(new Date((await publicPurchase.json()).finalDeadline).toISOString()).toBe(utcDeadline.toISOString());
    await buyer.getByRole('link', { name: '로그인하고 참여하기' }).click();
    await login(buyer, buyers[0]);
    await buyer.getByRole('button', { name: '참여 신청' }).click();
    await expect(buyer.getByRole('heading', { name: '참여 상세' })).toBeVisible();
    const acceptedResponse = buyer.waitForResponse((response) =>
      response.url().endsWith('/payment-attempts') && response.request().method() === 'POST');
    await buyer.getByRole('button', { name: '결제 요청', exact: true }).click();
    expect((await acceptedResponse).status()).toBe(202);
    await expect(buyer.getByRole('heading', { name: '결제 결과' })).toBeVisible();
    await expect(buyer.getByText('결제 승인', { exact: true })).toBeVisible({ timeout: 60_000 });

    await buyer.goto(sellerPath);
    await expect(buyer.getByRole('heading', { name: '접근 권한이 없습니다' })).toBeVisible();
    expect((await buyer.request.get('/api/group-purchases/mine')).status()).toBe(403);
  } finally {
    await buyerContext.close();
  }
});
