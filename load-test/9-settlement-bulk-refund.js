import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

// ── 공구 마감 판정 배치: 미달성 "전원 환불"이 한 번에 몰릴 때 ──
//
// PaymentStateService.refund()가 트랜잭션을 커밋하면 OutboxDispatchListener가
// AFTER_COMMIT 시점에 그 자리에서 곧바로 point-service/product-service를 호출한다
// (비동기 디스패치가 아니라 같은 스레드의 동기 호출). GroupBuySettlementService.runOnce()는
// 결제를 for 루프로 하나씩 처리하므로, 인기 공구 하나가 미달성으로 "전원 환불"되면
// 이 동기 호출이 N번 그대로 직렬로 쌓인다.
//
// 측정 대상:
//   1. settlement/run 1회 호출이 결제 건수에 비례해 얼마나 오래 걸리는가
//      (5분 cron 주기 안에 못 끝나면 다음 회차와 겹친다 — 8번 스크립트가 다루는 경쟁 상황으로 이어짐)
//   2. 그 안에서 포인트 복구가 몇 건이나 누락/지연되는가

const settlementRunDuration = new Trend('settlement_run_duration_ms', true);
const leftCompletedAfterWait = new Counter('left_completed_after_wait');
const pointNotRestored = new Counter('point_not_restored');

const PAYMENT_URL = __ENV.PAYMENT_URL || 'http://localhost:8085';
const PRODUCT_URL = __ENV.PRODUCT_URL || 'http://localhost:8082';
const POINT_URL = __ENV.POINT_URL || 'http://localhost:8084';

const RUN_TAG = Date.now();
const TITLE = `대량환불몰림-${RUN_TAG}`;
const PAYMENT_COUNT = Number(__ENV.PAYMENT_COUNT || 500);
const MIN_COUNT = PAYMENT_COUNT + 100000;  // 절대 못 채우는 수 — 전원 미달성 환불 대상으로 고정
const POINT_USED = 100;
const EARN_AMOUNT = 10000;
const POLL_INTERVAL_S = 5;
const MAX_WAIT_S = 180;

export const options = {
  scenarios: {
    single_run: {
      executor: 'shared-iterations',
      vus: 1,
      iterations: 1,
      maxDuration: '10m',
    },
  },
  setupTimeout: '300s',
  teardownTimeout: '300s',
};

export function setup() {
  const headers = { 'Content-Type': 'application/json' };

  const sellRes = http.post(`${PRODUCT_URL}/sell`, JSON.stringify({
    title: TITLE,
    managerId: `mgr-${RUN_TAG}`,
    price: POINT_USED,
    min_count: MIN_COUNT,
    stock: PAYMENT_COUNT + 10,
    info: '대량 미달성 환불 몰림 테스트',
    category: 'test',
    finishDate: Date.now() - 2 * 24 * 60 * 60 * 1000,
  }), { headers });
  if (sellRes.status !== 200 && sellRes.status !== 201) {
    throw new Error(`공구 생성 실패: ${sellRes.status} ${sellRes.body}`);
  }
  const productId = JSON.parse(sellRes.body)._id;

  const userIds = [];
  for (let i = 0; i < PAYMENT_COUNT; i++) {
    const userId = `bulk-refund-${RUN_TAG}-${i}`;
    userIds.push(userId);

    http.post(`${POINT_URL}/point/earn`, JSON.stringify({
      userId, amount: EARN_AMOUNT, description: '대량 환불 테스트 초기 포인트',
    }), { headers });

    const payRes = http.post(`${PAYMENT_URL}/payment`, JSON.stringify({
      orderId: `bulk-refund-${RUN_TAG}-${i}`,
      userId, title: TITLE, quantity: 1, unitPrice: POINT_USED,
      pointUsed: POINT_USED, paymentMethod: 'POINT', cardId: null, productId,
    }), { headers });

    if (payRes.status !== 200) {
      console.log(`[WARN] 결제 생성 실패 (${i}): ${payRes.status} ${payRes.body}`);
    }
    if (i > 0 && i % 100 === 0) {
      console.log(`  결제 생성 진행: ${i}/${PAYMENT_COUNT}`);
    }
  }

  console.log('==============================================');
  console.log('  대량 미달성 환불 몰림 테스트');
  console.log(`  공구: ${TITLE} (productId=${productId})`);
  console.log(`  COMPLETED 결제 ${PAYMENT_COUNT}건 생성 완료 — min_count=${MIN_COUNT} → 전원 환불 대상`);
  console.log('==============================================');

  return { productId, userIds };
}

export default function () {
  const start = Date.now();
  const res = http.post(`${PAYMENT_URL}/payment/settlement/run`, null, { timeout: '300s' });
  const dur = Date.now() - start;
  settlementRunDuration.add(dur);

  let report = {};
  try { report = JSON.parse(res.body); } catch (e) {}
  console.log(`settlement/run 응답: status=${res.status} duration=${dur}ms judged=${report.judged} refunded=${report.refunded}`);
  console.log(`→ 환불 1건당 평균 ${(dur / PAYMENT_COUNT).toFixed(1)}ms (순차 보상 호출 비용)`);
}

export function teardown(data) {
  let waited = 0;
  let remaining = PAYMENT_COUNT;

  while (waited < MAX_WAIT_S) {
    const listRes = http.get(`${PAYMENT_URL}/payment/product/${encodeURIComponent(TITLE)}`);
    const payments = listRes.status === 200 ? JSON.parse(listRes.body) : [];
    remaining = payments.filter((p) => p.status === 'COMPLETED').length;
    console.log(`[수렴 대기 ${waited}s] 아직 COMPLETED: ${remaining}건`);
    if (remaining === 0) break;
    sleep(POLL_INTERVAL_S);
    waited += POLL_INTERVAL_S;
  }
  leftCompletedAfterWait.add(remaining);

  const sampleSize = Math.min(100, data.userIds.length);
  let notRestored = 0;
  for (let i = 0; i < sampleSize; i++) {
    const userId = data.userIds[i];
    const pointRes = http.get(`${POINT_URL}/point/${userId}`);
    if (pointRes.status === 200) {
      const available = JSON.parse(pointRes.body).availablePoints;
      if (available < EARN_AMOUNT) {
        notRestored++;
        console.log(`[NOT_RESTORED] ${userId} 잔액=${available} (기대 ${EARN_AMOUNT})`);
      }
    }
  }
  pointNotRestored.add(notRestored);

  console.log('=== 최종 판정 ===');
  console.log(`  수렴까지 대기: ${waited}초, 미수렴 COMPLETED: ${remaining}건 (0이어야 정상)`);
  console.log(`  포인트 미복구(샘플 ${sampleSize}명 중): ${notRestored}건 (0이어야 정상)`);
}
