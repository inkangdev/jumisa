package com.jumisa.repository

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

/**
 * 저평가 점수 산출/적재. (기능정의서 v1.6: 점수 = PER25% + PBR25% + EV/EBITDA20% + 성장률15% + 모멘텀15%, 품질 게이트 통과 종목만 대상)
 *
 * 지표(가용 데이터로 직접 계산 — stock_financials 의 eps/bps 는 미적재라 사용 안 함):
 *   PER       = 시총 / 순이익            (낮을수록 저평가)
 *   PBR       = 시총 / 순자본            (낮을수록 저평가)
 *   EV/EBITDA ≈ (시총 + 총부채) / 영업이익 (낮을수록 저평가, 현금·감가상각 미반영 근사)
 *   성장률    = (당기매출 - 전기매출) / |전기매출|  (높을수록 좋음)
 *   모멘텀    = (현재가 - 60거래일 전 종가) / 60거래일 전 종가 (약 3개월 추세, 높을수록 좋음, v1.6 신규)
 *
 * 순수 밸류 지표(PER/PBR/EV/EBITDA)만으로는 "싸지만 계속 하락하는" 종목도 1위가 될 수 있어(밸류 트랩과는
 * 다른 문제 — 재무는 건전해도 시장이 안 쳐주는 케이스), 최근 추세를 점수에 반영해 가중치 일부를 배분한다.
 * 게이트(탈락 시 랭킹 제외)로 두지 않고 점수 요소로 넣은 이유는, 단기 조정 종목까지 통째로 배제하면
 * 반등 초입 종목까지 놓칠 수 있기 때문 — 대신 하락 추세 종목은 백분위가 낮아져 자연히 순위가 밀린다.
 *
 * 품질 게이트(밸류 트랩 배제, v1.5) — 아래 전부 충족해야 점수 산출 대상:
 *   순이익 > 0, 영업이익 > 0, ROE(순이익/자기자본) >= 5%, 부채비율(총부채/자기자본) <= 200%(데이터 없으면 통과),
 *   매출 성장률 >= -10%(데이터 없으면 통과). 게이트 탈락 종목은 점수 미산출(랭킹 제외).
 *
 * 시총 = stock_price_snapshot 최신값(없으면 현재가 × 상장주식수), 재무 = stock_financials 최신 연간(fsc),
 * 모멘텀 = stock_daily 일봉(최신가 vs 60거래일 전 종가).
 * 게이트 통과 종목만 대상으로 각 지표를 백분위(0~100)로 점수화 후 가중합. 유효 지표만으로 가중치 정규화.
 * PER/PBR 원값도 함께 저장(스크리너 표시·필터용).
 */
@Repository
class UndervalueRepository(private val jdbc: JdbcTemplate) {

    /** 저평가 점수 산출 + 적재(기준일 = Asia/Seoul 오늘, 같은 날 재실행 시 upsert). @return 적재/갱신 행 수 */
    fun computeAndStore(): Int = jdbc.update(SQL)

    private companion object {
        const val SQL = """
            insert into undervalue_score
              (base_date, stock_code, total_score, rank, per_score, pbr_score, ev_ebitda_score, growth_score, momentum_score, per, pbr)
            with latest_snap as (
                select distinct on (stock_code) stock_code, close_price as current_price, market_cap_eokwon
                from stock_daily
                order by stock_code, base_date desc
            ),
            latest_fin as (
                select distinct on (stock_code) stock_code, base_ym,
                       revenue_eok, op_profit_eok, net_income_eok, total_equity_eok, total_debt_eok
                from stock_financials
                where source = 'fsc'
                order by stock_code, base_ym desc
            ),
            prev_fin as (
                select distinct on (f.stock_code) f.stock_code, f.revenue_eok
                from stock_financials f
                join latest_fin l on l.stock_code = f.stock_code
                where f.source = 'fsc' and f.base_ym < l.base_ym
                order by f.stock_code, f.base_ym desc
            ),
            -- 모멘텀: 종목별 최신 종가(rn=1) vs 약 60거래일 전 종가(rn=61) ≈ 3개월 추세
            daily_ranked as (
                select stock_code, close_price,
                       row_number() over (partition by stock_code order by base_date desc) as rn
                from stock_daily
            ),
            momentum as (
                select cur.stock_code,
                       case when past.close_price > 0
                            then (cur.close_price - past.close_price)::numeric / past.close_price
                       end as momentum
                from (select stock_code, close_price from daily_ranked where rn = 1)  cur
                join (select stock_code, close_price from daily_ranked where rn = 61) past
                  on past.stock_code = cur.stock_code
            ),
            base as (
                select st.stock_code,
                       coalesce(snap.market_cap_eokwon,
                                snap.current_price::numeric * st.listed_shares / 1e8) as mcap,
                       fin.net_income_eok, fin.total_equity_eok, fin.total_debt_eok,
                       fin.op_profit_eok, fin.revenue_eok, pf.revenue_eok as prev_revenue,
                       mom.momentum
                from stock st
                join latest_snap snap on snap.stock_code = st.stock_code
                join latest_fin  fin  on fin.stock_code  = st.stock_code
                left join prev_fin pf  on pf.stock_code  = st.stock_code
                left join momentum mom on mom.stock_code = st.stock_code
                where st.is_tradable
            ),
            metrics as (
                select stock_code, net_income_eok, op_profit_eok, total_equity_eok, total_debt_eok,
                       case when net_income_eok  > 0 and mcap > 0 then mcap / net_income_eok end as per,
                       case when total_equity_eok > 0 and mcap > 0 then mcap / total_equity_eok end as pbr,
                       case when op_profit_eok   > 0 and mcap > 0
                            then (mcap + coalesce(total_debt_eok, 0)) / op_profit_eok end as ev_ebitda,
                       case when prev_revenue is not null and prev_revenue <> 0 and revenue_eok is not null
                            then (revenue_eok - prev_revenue)::numeric / abs(prev_revenue) end as growth,
                       momentum
                from base
            ),
            -- 품질 게이트: 순이익>0, 영업이익>0, ROE>=5%, 부채비율<=200%(데이터 없으면 통과), 성장률>=-10%(데이터 없으면 통과)
            gated as (
                select * from metrics
                where net_income_eok > 0
                  and op_profit_eok > 0
                  and total_equity_eok > 0
                  and (net_income_eok / total_equity_eok) >= 0.05
                  and (total_debt_eok is null or total_debt_eok / total_equity_eok <= 2.0)
                  and (growth is null or growth >= -0.10)
            ),
            per_s as (select stock_code, (1 - percent_rank() over (order by per)) * 100 as s from gated where per is not null),
            pbr_s as (select stock_code, (1 - percent_rank() over (order by pbr)) * 100 as s from gated where pbr is not null),
            ev_s  as (select stock_code, (1 - percent_rank() over (order by ev_ebitda)) * 100 as s from gated where ev_ebitda is not null),
            gr_s  as (select stock_code, (percent_rank() over (order by growth)) * 100 as s from gated where growth is not null),
            mom_s as (select stock_code, (percent_rank() over (order by momentum)) * 100 as s from gated where momentum is not null),
            combined as (
                select m.stock_code, m.per as per_val, m.pbr as pbr_val,
                       p.s as per_score, b.s as pbr_score, e.s as ev_score, g.s as growth_score, mo.s as momentum_score,
                       (coalesce(p.s,0)*0.25 + coalesce(b.s,0)*0.25 + coalesce(e.s,0)*0.20 + coalesce(g.s,0)*0.15 + coalesce(mo.s,0)*0.15) as weighted,
                       ((case when p.s is not null then 0.25 else 0 end)
                      + (case when b.s is not null then 0.25 else 0 end)
                      + (case when e.s is not null then 0.20 else 0 end)
                      + (case when g.s is not null then 0.15 else 0 end)
                      + (case when mo.s is not null then 0.15 else 0 end)) as wsum
                from gated m
                left join per_s p on p.stock_code = m.stock_code
                left join pbr_s b on b.stock_code = m.stock_code
                left join ev_s  e on e.stock_code = m.stock_code
                left join gr_s  g on g.stock_code = m.stock_code
                left join mom_s mo on mo.stock_code = m.stock_code
            ),
            final as (
                select stock_code,
                       round(per_score::numeric, 2)      as per_score,
                       round(pbr_score::numeric, 2)      as pbr_score,
                       round(ev_score::numeric, 2)       as ev_ebitda_score,
                       round(growth_score::numeric, 2)   as growth_score,
                       round(momentum_score::numeric, 2) as momentum_score,
                       round((weighted / wsum)::numeric, 2) as total_score,
                       round(per_val, 2) as per,
                       round(pbr_val, 2) as pbr
                from combined
                where wsum > 0
            )
            select (now() at time zone 'Asia/Seoul')::date as base_date,
                   stock_code, total_score,
                   rank() over (order by total_score desc) as rank,
                   per_score, pbr_score, ev_ebitda_score, growth_score, momentum_score, per, pbr
            from final
            on conflict (base_date, stock_code) do update set
                total_score     = excluded.total_score,
                rank            = excluded.rank,
                per_score       = excluded.per_score,
                pbr_score       = excluded.pbr_score,
                ev_ebitda_score = excluded.ev_ebitda_score,
                growth_score    = excluded.growth_score,
                momentum_score  = excluded.momentum_score,
                per             = excluded.per,
                pbr             = excluded.pbr
        """
    }
}
