# 대결 로직 보완 — 종료 후 순위 변동 수정 (이슈 #32)

작업자: yeoneelee / 2026-07-15

## 문제

`대결 종료 후에도 종목 시세정보를 받아오기 때문에 최종 순위에 변동이 있음` (GitHub #32, bug)

`BattleBotService.runOnce()`가 방 `endsAt`을 지나면 status를 `finished`로 바꾸지만,
`BattleService.getRanking()` / `getMyPortfolio()` / `getParticipantPortfolio()`는
종료 여부와 무관하게 항상 `repo.findLatestPrice()`(DB 전체 최신 시세)로 평가금액을 계산했다.
시세 적재 배치는 대결 종료와 무관하게 계속 돌기 때문에, 종료된 대결도 새 시세가 쌓일 때마다
최종 순위·평가액이 계속 바뀌는 버그였다.

## 원인

`stock_price_snapshot`에서 "가장 최신 1건"만 조회 — 대결의 `endsAt` 시점을 전혀 고려하지 않음.

## 구현

### 백엔드 (스키마 변경 없음 — 신규 쿼리만 추가)
- `BattleRepository`
  - `findPriceAsOf(stockCode, asOf: Instant): Int?` 추가 — `snapshot_at <= asOf` 중 최신 1건.
  - 기존 `idx_snapshot_stock_time (stock_code, snapshot_at desc)` 인덱스로 커버되어 마이그레이션 불필요.
- `BattleService`
  - `priceOf(room, stockCode)` 헬퍼 추가: `room.status == "finished"`면 `findPriceAsOf(stockCode, room.endsAt)`로 종료 시점 가격 고정, 아니면 기존처럼 `findLatestPrice()`.
  - `getRanking()`이 `priceOf()` 사용하도록 변경.
  - `portfolioOf()`에 `room` 파라미터 추가, `getMyPortfolio()` / `getParticipantPortfolio()`가 room을 조회해 전달.

### 프론트 — 종료된 대결의 "현재가" 라벨 정정
- 배경: 백엔드 수정 후 `finished` 방의 `holding.currentPrice`는 실제로는 endsAt 시점에 고정된 과거 가격인데,
  화면엔 항상 "현재"라고 표시되어 있어 같은 종목이 다른 화면(진행 중 대결, 종목 상세)의 실시간 시세와
  달라 보이는 표시상 불일치가 있었음. 계산(정합성)은 맞지만 라벨이 오해를 유발하는 문제.
- `ActiveBattle.tsx`
  - `roomStatus`를 `RankTab` → `AnimatedRankRow` → `HoldingsPanel`, 그리고 `MyTab`까지 prop으로 전달.
  - `HoldingsPanel` / `MyTab`에서 `curLabel = roomStatus === "finished" ? "종료 시점" : "현재"` 로 분기,
    보유 종목 표시 문구를 `평균 X → {curLabel} Y` 형태로 변경.
  - `TradeTab`(거래 탭)은 `finished`일 땐 애초에 탭 자체가 숨겨지므로 수정 불필요.

## 검증
- `./gradlew compileKotlin` 통과.
- `npx tsc --noEmit` (frontend) 통과.
- 로컬 실행 확인용으로 8080 포트 기존 프로세스 종료 후 재기동 가능 상태로 정리.

## 비고 / 후속
- 대결 기간(14/30일)이 길 경우, `stock_price_snapshot`은 7일 경과분이 정리 배치로 삭제되므로 `endsAt` 시점 스냅샷이 이미 삭제됐을 수 있음 — 이 경우 `findPriceAsOf`가 null을 반환하고 기존과 동일하게 `avgPrice`로 폴백(기존 로직 유지, 이번 수정으로 새로 생긴 문제 아님).
- **잔여 리스크(미해결)**: `endsAt`이 지나도 `BattleBotScheduler`가 다음 틱에서 실제로 `finished`로 전환해줘야 가격이 고정됨.
  - 스케줄러는 평일 09~15시 매시 5분에만 돌고, 그마저도 "최근 90분 내 신선한 시세 스냅샷"이 있어야 `finished` 체크 로직까지 도달함(`BattleBotService.runOnce()`).
  - 따라서 `endsAt`이 주말/공휴일에 걸리거나 시세 배치(`batch` 모듈, `runPriceSnapshot` 평일 9~15시 5분마다)가 지연되면, "끝났지만 아직 active"인 창이 최대 며칠까지 벌어질 수 있고 그 사이엔 여전히 최신가로 순위가 흔들림.
  - 완전히 막으려면 `priceOf()` 판단 기준을 `room.status == "finished"` 대신 `Instant.now() >= room.endsAt` 로 바꿔 스케줄러 전환을 기다리지 않고 즉시 고정하는 방법이 있음 — 이번 작업 범위에서는 보류, 필요 시 후속 작업으로.