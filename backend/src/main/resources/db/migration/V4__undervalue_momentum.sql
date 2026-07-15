-- ─────────────────────────────────────────────
-- 저평가 점수 모멘텀(추세) 요소 추가 (기능정의서 v1.6)
-- 점수 = PER25% + PBR25% + EV/EBITDA20% + 성장률15% + 모멘텀(3개월/60거래일 수익률)15%
-- (기존 PER30/PBR30/EV·EBITDA25/성장률15 에서 모멘텀 신설분만큼 비례 축소)
-- ─────────────────────────────────────────────
alter table undervalue_score add column if not exists momentum_score numeric(6,2);

comment on column undervalue_score.momentum_score is '세부: 모멘텀(최근 3개월/60거래일 수익률) 기여 점수 (0~100)';

comment on table undervalue_score is '저평가 점수/랭킹 히스토리. 점수 = PER25% + PBR25% + EV/EBITDA20% + 성장률15% + 모멘텀15% (기능정의서 v1.6). undervalueScoreJob(1시간 주기) 적재.';
