import http from 'k6/http';
import { sleep } from 'k6';
import { Counter } from 'k6/metrics';

// ── 공구 마감 판정 배치 vs 실시간 결제 경쟁 ──
//
// GroupBuySettlementService.runOnce()는 공구당 판정은 한 번만 하지만, 그 이후에도
// 매 회차 "아직 COMPLETED인 결제"를 다시 긁어서 처리한다. 그래서 판정이 끝난 뒤에
// 늦게 들어온 결제도 다음 회차에서 같은 결과(성사/환불)로 정리되는 게 설계 의도다.
//
// 이 스크립트는 그 의도가 실제로 지켜지는지 확인한다: 결제가 끊임없이 들어오는
// 동안 배치를 아주 짧은 주기(1초)로 반복 실행해서, "판정 직후 들어온 결제"가
// COMPLETED에 영원히 멈춰 있지 않는지 본다.

const stuckCompleted = new Counter('stuck_completed');

const PAYMENT_URL = __ENV.PAYMENT_URL || 'http://localhost:8085';
const PRODUCT_URL = __ENV.PRODUCT_URL || 'http://localhost:8082';
const POINT_URL = __ENV.POINT_URL || 'http://localhost:8084';

const RUN_TAG = Date.now();
const TITLE = `배치대실시간결제-${RUN_TAG}`;
const MIN_COUNT = 999999;   // 항상 미달성 → 환불 경로로 고정, "도착 시점"만 변수로 둔다
const POINT_USED = 100;
const EARN_AMOUNT = 10000;
const TEST_DURATION_S = 30;

export const options = {
  scenarios: {
    // 마감일은 이미 지났지만 계속 새로 들어오는 주문 — order-service 처리 지연,
    // 클라이언트가 이미 열어둔 페이지 등으로 마감 이후에도 결제가 들어오는 상황 재현
    checkout: {
      executor: 'constant-vus',
      vus: 5,
      duration: `${TEST_DURATION_S}s`,
      exec: 'checkout',
    },
    // 5분 cron 대신 1초 주기로 배치를 돌려, 짧은 테스트 안에서 "결제 생성"과
    // "배치 실행"이 겹칠 확률을 인위적으로 높인다
    settlementPoller: {
      executor: 'constant-vus',
      vus: 1,
      duration: `${TEST_DURATION_S + 10}s`,
      exec: 'settlementPoller',
    },
  },
  thresholds: {
    stuck_completed: ['count<1'],
  },
  teardownTimeout: '120s',
};

export function setup() {
  const headers = { 'Content-Type': 'application/json' };
  const sellRes = http.post(`${PRODUCT_URL}/sell`, JSON.stringify({
    title: TITLE,
    managerId: `mgr-${RUN_TAG}`,
    price: POINT_USED,
    min_count: MIN_COUNT,
    stock: 100000,
    info: '배치 vs 실시간 결제 경쟁 테스트',
    category: 'test',
    finishDate: Date.now() - 2 * 24 * 60 * 60 * 1000,
  }), { headers });
  if (sellRes.status !== 200 && sellRes.status !== 201) {
    throw new Error(`공구 생성 실패: ${sellRes.status} ${sellRes.body}`);
  }
  const productId = JSON.parse(sellRes.body)._id;

  console.log('==============================================');
  console.log('  배치 vs 실시간 결제 경쟁 테스트');
  console.log(`  공구: ${TITLE} (productId=${productId})`);
  console.log(`  ${TEST_DURATION_S}초 동안 결제 생성 + 1초 주기 settlement/run 동시 실행`);
  console.log('==============================================');

  return { productId };
}

export function checkout(data) {
  const headers = { 'Content-Type': 'application/json' };
  const userId = `live-checkout-${RUN_TAG}-${__VU}-${__ITER}`;
  const orderId = `live-${RUN_TAG}-${__VU}-${__ITER}`;

  http.post(`${POINT_URL}/point/earn`, JSON.stringify({
    userId, amount: EARN_AMOUNT, description: '실시간 결제 테스트 초기 포인트',
  }), { headers, timeout: '5s' });

  http.post(`${PAYMENT_URL}/payment`, JSON.stringify({
    orderId, userId, title: TITLE, quantity: 1, unitPrice: POINT_USED,
    pointUsed: POINT_USED, paymentMethod: 'POINT', cardId: null, productId: data.productId,
  }), { headers, timeout: '10s' });

  sleep(0.2);
}

export function settlementPoller() {
  const res = http.post(`${PAYMENT_URL}/payment/settlement/run`, null, { timeout: '15s' });
  if (res.status === 200) {
    try {
      const r = JSON.parse(res.body);
      if (r.refunded > 0 || r.settled > 0 || r.judged > 0) {
        console.log(`[SETTLEMENT] judged=${r.judged} settled=${r.settled} refunded=${r.refunded}`);
      }
    } catch (e) {}
  }
  sleep(1);
}

export function teardown() {
  console.log('마무리 settlement/run 5회 추가 실행 (잔여 결제 정리 + Kafka/Outbox 수렴 대기)...');
  for (let i = 0; i < 5; i++) {
    http.post(`${PAYMENT_URL}/payment/settlement/run`, null, { timeout: '15s' });
    sleep(5);
  }

  const listRes = http.get(`${PAYMENT_URL}/payment/product/${encodeURIComponent(TITLE)}`);
  const payments = listRes.status === 200 ? JSON.parse(listRes.body) : [];
  const stillCompletedCount = payments.filter((p) => p.status === 'COMPLETED').length;
  const refunded = payments.filter((p) => p.status === 'REFUNDED').length;

  stuckCompleted.add(stillCompletedCount);

  console.log('=== 최종 판정 ===');
  console.log(`  생성된 결제: ${payments.length}건`);
  console.log(`  REFUNDED: ${refunded}건, 여전히 COMPLETED: ${stillCompletedCount}건 (0이어야 정상)`);
  if (stillCompletedCount > 0) {
    console.log('[FAIL] 배치가 판정 이후 늦게 도착한 결제를 놓쳤다 — 다음 회차에서도 안 걸린 결제가 있다');
  }
}
