import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

// ── 공구 마감 판정 배치: 멀티 인스턴스 동시 실행 경쟁 검증 ──
//
// GroupBuySettlementService.runOnce()는 judge()만 유니크 제약(product_id)으로
// 중복 판정을 막는다. 그 뒤의 환불 루프는 PaymentStateService.refund()의
// transitionStatus(id, COMPLETED, REFUNDED) CAS 업데이트로 막는 구조다.
// 분산 락은 없다 — payment-service가 여러 인스턴스로 떠 있으면 같은 cron tick에
// 전부 runOnce()를 돌린다. 이 테스트는 그 상황을 그대로 재현해서
// 이중 환불 / 포인트 과복구가 실제로 안 생기는지 확인한다.
//
// 검증 대상: POST /payment/settlement/run (PaymentController)

const doubleRefundDetected = new Counter('double_refund_detected');
const pointOverRestored = new Counter('point_over_restored');
const settlementRunDuration = new Trend('settlement_run_duration_ms', true);

const PAYMENT_URL = __ENV.PAYMENT_URL || 'http://localhost:8085';
const PRODUCT_URL = __ENV.PRODUCT_URL || 'http://localhost:8082';
const POINT_URL = __ENV.POINT_URL || 'http://localhost:8084';

const RUN_TAG = Date.now();
const TITLE = `정산배치경쟁-${RUN_TAG}`;
const PAYMENT_COUNT = 80;     // min_count보다 적게 — 전원 FAILED(환불) 경로를 타게 한다
const MIN_COUNT = 200;
const POINT_USED = 100;
const EARN_AMOUNT = 10000;
const CONCURRENT_INSTANCES = 10;  // 같은 cron tick에 깨어났다고 가정하는 인스턴스 수

export const options = {
  scenarios: {
    // 10개 VU가 각자 정확히 1번씩, 테스트 시작과 동시에 settlement/run을 때린다.
    // = 분산 락 없이 10대의 payment-service가 같은 cron tick에 배치를 돌리는 상황.
    racing_instances: {
      executor: 'shared-iterations',
      vus: CONCURRENT_INSTANCES,
      iterations: CONCURRENT_INSTANCES,
      maxDuration: '60s',
    },
  },
  thresholds: {
    double_refund_detected: ['count<1'],
    point_over_restored: ['count<1'],
  },
  setupTimeout: '120s',
  teardownTimeout: '120s',
};

export function setup() {
  const headers = { 'Content-Type': 'application/json' };

  // 공구 생성 — 마감일을 이틀 전으로 박아서 배치가 즉시 FAILED로 판정하게 한다
  const sellRes = http.post(`${PRODUCT_URL}/sell`, JSON.stringify({
    title: TITLE,
    managerId: `mgr-${RUN_TAG}`,
    price: POINT_USED,
    min_count: MIN_COUNT,
    stock: 1000,
    info: '정산 배치 동시 실행 경쟁 테스트',
    category: 'test',
    finishDate: Date.now() - 2 * 24 * 60 * 60 * 1000,
  }), { headers });

  if (sellRes.status !== 200 && sellRes.status !== 201) {
    throw new Error(`공구 생성 실패: ${sellRes.status} ${sellRes.body}`);
  }
  const productId = JSON.parse(sellRes.body)._id;

  const userIds = [];
  for (let i = 0; i < PAYMENT_COUNT; i++) {
    const userId = `settle-race-${RUN_TAG}-${i}`;
    userIds.push(userId);

    http.post(`${POINT_URL}/point/earn`, JSON.stringify({
      userId, amount: EARN_AMOUNT, description: '정산 배치 테스트 초기 포인트',
    }), { headers });

    const payRes = http.post(`${PAYMENT_URL}/payment`, JSON.stringify({
      orderId: `settle-race-${RUN_TAG}-${i}`,
      userId,
      title: TITLE,
      quantity: 1,
      unitPrice: POINT_USED,
      pointUsed: POINT_USED,
      paymentMethod: 'POINT',
      cardId: null,
      productId,
    }), { headers });

    if (payRes.status !== 200) {
      throw new Error(`결제 생성 실패 (${i}): ${payRes.status} ${payRes.body}`);
    }
  }

  console.log('==============================================');
  console.log('  정산 배치 동시 실행 경쟁 테스트');
  console.log(`  공구: ${TITLE} (productId=${productId})`);
  console.log(`  결제 ${PAYMENT_COUNT}건 생성 (min_count=${MIN_COUNT} → 전원 미달성 환불 대상)`);
  console.log(`  ${CONCURRENT_INSTANCES}개 VU가 동시에 /payment/settlement/run 호출`);
  console.log('==============================================');

  return { productId, userIds };
}

export default function () {
  const start = Date.now();
  const res = http.post(`${PAYMENT_URL}/payment/settlement/run`, null, { timeout: '30s' });
  settlementRunDuration.add(Date.now() - start);

  if (res.status === 200) {
    try {
      const report = JSON.parse(res.body);
      console.log(`[VU${__VU}] judged=${report.judged} settled=${report.settled} refunded=${report.refunded}`);
    } catch (e) {}
  } else {
    console.log(`[VU${__VU}] settlement/run 실패: ${res.status} ${res.body}`);
  }
}

export function teardown(data) {
  console.log('Outbox/Kafka 수렴 대기 30초...');
  sleep(30);

  const listRes = http.get(`${PAYMENT_URL}/payment/product/${encodeURIComponent(TITLE)}`);
  const payments = listRes.status === 200 ? JSON.parse(listRes.body) : [];

  const statusCount = {};
  for (const p of payments) {
    statusCount[p.status] = (statusCount[p.status] || 0) + 1;
  }

  console.log('=== 최종 결제 상태 분포 ===');
  console.log(JSON.stringify(statusCount));

  const stillCompleted = statusCount['COMPLETED'] || 0;
  const refunded = statusCount['REFUNDED'] || 0;
  if (stillCompleted > 0) {
    console.log(`[FAIL] ${stillCompleted}건이 여전히 COMPLETED — 배치가 누락한 결제가 있다`);
  }
  if (refunded !== PAYMENT_COUNT) {
    doubleRefundDetected.add(Math.abs(refunded - PAYMENT_COUNT));
    console.log(`[FAIL] 환불 건수 불일치: 기대 ${PAYMENT_COUNT}, 실제 ${refunded}`);
  }

  // 포인트 이중 복구 여부 — earn 10000 - use 100 + restore 100 = 10000이어야 한다
  let overRestoredUsers = 0;
  for (const userId of data.userIds) {
    const pointRes = http.get(`${POINT_URL}/point/${userId}`);
    if (pointRes.status === 200) {
      const available = JSON.parse(pointRes.body).availablePoints;
      if (available > EARN_AMOUNT) {
        overRestoredUsers++;
        console.log(`[OVER_RESTORE] ${userId} 잔액=${available} (기대 ${EARN_AMOUNT})`);
      }
    }
  }
  pointOverRestored.add(overRestoredUsers);

  console.log(`=== 최종 판정: 이중환불=${Math.max(0, refunded - PAYMENT_COUNT)}건, 포인트 과복구=${overRestoredUsers}명 ===`);
}
