"""SONA Grafana 대시보드 5개 생성기.

repo 형식(__inputs + ${DS_PROMETHEUS}/${DS_LOKI})으로 이 파일과 같은 폴더에 쓴다.
--deploy DIR --prom-uid UID --loki-uid UID 를 주면 데이터소스 uid 를 넣은 사본을 DIR 에도 쓴다
(API 로 올릴 때용. DIR 은 저장소 밖에 둔다).
원칙: p95(버킷 추정치) 대신 평균·최대, 이름은 한국어, 위에서 아래로 "지금 상태 → 추이 → 상세".
"""

import argparse
import json
from pathlib import Path

PROM = {"type": "prometheus", "uid": "${DS_PROMETHEUS}"}
LOKI = {"type": "loki", "uid": "${DS_LOKI}"}
P = 'app="sona", env="prd", job="sona-api"'
NODE = 'app="sona", env="prd", job="integrations/unix"'
LOG = 'app="sona", env="prd", service="api-spring"'
HTTP = f'{P}, uri!~"/actuator.*|/api/health"'
NOISE = "org.apache.(pdfbox|fontbox)"

# 예상 비용용 gpt-6-luna 공시 단가 (USD / 100만 토큰). 서버 sona.llm.pricing 설정과 별개로 대시보드에서 계산
LLM_PRICE_INPUT_PER_1M = 0.10
LLM_PRICE_OUTPUT_PER_1M = 0.50

GREEN, YELLOW, ORANGE, RED, BLUE = "green", "#EAB839", "orange", "red", "blue"

PROMPT_NAMES = {
    "section_rider_issue": "분석(section) · 특약 쟁점 판정",
    "section_question_generation": "분석(section) · 질문 생성",
    "section_question_review": "분석(section) · 품질 심사",
    "section_option_rewrite": "분석(section) · 오답 다시 쓰기",
    "review_product_analysis": "분석(pdf) · 상품 분석",
    "review_question_drafts": "분석(pdf) · 질문 생성",
    "review_question_reasons": "분석(pdf) · 이유 다듬기",
    "guide_hard_terms": "실험 · 어려운 용어 뽑기",
    "persona_read": "실험 · 페르소나 메모",
    "persona_answer": "실험 · 페르소나 답변",
    "revision_suggest": "수정 제안",
}
STAGE_NAMES = {
    "DOCUMENT_READ": "1 문서 읽기",
    "SECTION_SCOPE": "2 범위 고르기",
    "QUESTION_INPUT": "2 입력 준비",
    "QUESTION_GENERATION": "3 질문 생성",
    "QUESTION_REVIEW": "4 품질·찍기 심사",
    "QUESTION_REWRITE": "5 오답 다시 쓰기",
    "EVIDENCE_VALIDATION": "6 근거 확인",
    "REASON_REWRITE": "6 이유 다듬기",
    "QUESTION_SAVE": "7 저장",
    "RECOVERY": "정리",
}


def value_mappings(names):
    return [{"type": "value", "options": {k: {"text": v, "index": i} for i, (k, v) in enumerate(names.items())}}]


def steps(*pairs):
    out = [{"color": pairs[0], "value": None}]
    for i in range(1, len(pairs), 2):
        out.append({"color": pairs[i + 1], "value": pairs[i]})
    return {"mode": "absolute", "steps": out}


def target(expr, ref="A", legend="", ds=PROM, instant=False, fmt="time_series", interval=None):
    t = {"refId": ref, "datasource": ds, "expr": expr, "legendFormat": legend}
    if ds is PROM:
        t.update({"range": not instant, "instant": instant, "format": fmt})
    else:
        t.update({"queryType": "instant" if instant else "range"})
    if interval:
        t["interval"] = interval
    return t


class Board:
    def __init__(self, uid, title, description, time_from, uses_loki=False):
        self.uid, self.title, self.description, self.time_from = uid, title, description, time_from
        self.uses_loki = uses_loki
        self.panels, self.y, self.x, self.row_h, self.next_id = [], 0, 0, 0, 1
        self.variables = []

    # 배치: 왼쪽부터 채우고 24칸 넘으면 다음 줄
    def _place(self, w, h):
        if self.x + w > 24:
            self.y += self.row_h
            self.x, self.row_h = 0, 0
        pos = {"h": h, "w": w, "x": self.x, "y": self.y}
        self.x += w
        self.row_h = max(self.row_h, h)
        return pos

    def _add(self, panel, w, h):
        panel["id"] = self.next_id
        self.next_id += 1
        panel["gridPos"] = self._place(w, h)
        self.panels.append(panel)
        return panel

    def row(self, title):
        if self.x:
            self.y += self.row_h
            self.x, self.row_h = 0, 0
        self.panels.append({"type": "row", "title": title, "collapsed": False, "panels": [],
                            "id": self.next_id, "gridPos": {"h": 1, "w": 24, "x": 0, "y": self.y}})
        self.next_id += 1
        self.y += 1

    def stat(self, title, targets, w=4, h=4, unit="short", decimals=None, thresholds=None, desc="",
             graph=False, mappings=None, text_mode="auto", time_today=False, ds=PROM, color_mode="value"):
        defaults = {"unit": unit, "color": {"mode": "thresholds"},
                    "thresholds": thresholds or steps(GREEN), "mappings": mappings or []}
        if decimals is not None:
            defaults["decimals"] = decimals
        p = {"type": "stat", "title": title, "description": desc, "datasource": ds, "targets": targets,
             "fieldConfig": {"defaults": defaults, "overrides": []},
             "options": {"reduceOptions": {"calcs": ["lastNotNull"], "fields": "", "values": False},
                         "colorMode": color_mode, "graphMode": "area" if graph else "none",
                         "justifyMode": "center", "textMode": text_mode, "orientation": "auto",
                         "showPercentChange": False, "wideLayout": True}}
        return self._add(p, w, h)

    def ts(self, title, targets, w=12, h=8, unit="short", desc="", bars=False, stack=False, overrides=None,
           decimals=None, ds=PROM, min0=True, interval=None):
        custom = {"drawStyle": "bars" if bars else "line", "lineWidth": 2, "fillOpacity": 80 if bars else 12,
                  "gradientMode": "opacity", "showPoints": "never", "spanNulls": True,
                  "stacking": {"mode": "normal" if stack else "none", "group": "A"},
                  "axisSoftMin": 0 if min0 else None}
        defaults = {"unit": unit, "color": {"mode": "palette-classic"}, "custom": custom}
        if decimals is not None:
            defaults["decimals"] = decimals
        p = {"type": "timeseries", "title": title, "description": desc, "datasource": ds, "targets": targets,
             "fieldConfig": {"defaults": defaults, "overrides": overrides or []},
             "options": {"legend": {"displayMode": "list", "placement": "bottom", "showLegend": True},
                         "tooltip": {"mode": "multi", "sort": "desc"}}}
        if interval:
            p["interval"] = interval
        return self._add(p, w, h)

    def bars(self, title, targets, w=12, h=8, unit="short", desc="", decimals=None, thresholds=None):
        defaults = {"unit": unit, "min": 0, "color": {"mode": "thresholds"},
                    "thresholds": thresholds or steps(BLUE)}
        if decimals is not None:
            defaults["decimals"] = decimals
        p = {"type": "bargauge", "title": title, "description": desc, "datasource": PROM, "targets": targets,
             "fieldConfig": {"defaults": defaults, "overrides": []},
             "options": {"orientation": "horizontal", "displayMode": "basic", "showUnfilled": True,
                         "valueMode": "color", "namePlacement": "left", "sizing": "auto",
                         "reduceOptions": {"calcs": ["lastNotNull"], "fields": "", "values": False}}}
        return self._add(p, w, h)

    def table(self, title, targets, columns, key_cols, w=24, h=9, desc="", sort_by=None, overrides=None,
              key_mappings=None):
        """columns: [(refId, 이름, unit, decimals)] / key_cols: [(라벨, 표시 이름)]"""
        rename = {f"Value #{ref}": name for ref, name, _, _ in columns}
        rename.update({k: v for k, v in key_cols})
        order = {k: i for i, (k, _) in enumerate(key_cols)}
        order.update({f"Value #{ref}": len(key_cols) + i for i, (ref, _, _, _) in enumerate(columns)})
        keep = {k for k, _ in key_cols} | {f"Value #{ref}" for ref, _, _, _ in columns}
        ovs = []
        for ref, name, unit, dec in columns:
            props = [{"id": "unit", "value": unit}]
            if dec is not None:
                props.append({"id": "decimals", "value": dec})
            ovs.append({"matcher": {"id": "byName", "options": name}, "properties": props})
        if key_mappings:
            ovs.append({"matcher": {"id": "byName", "options": key_cols[0][1]},
                        "properties": [{"id": "mappings", "value": value_mappings(key_mappings)},
                                       {"id": "custom.width", "value": 260}]})
        ovs += overrides or []
        p = {"type": "table", "title": title, "description": desc, "datasource": PROM, "targets": targets,
             "fieldConfig": {"defaults": {"custom": {"align": "auto", "cellOptions": {"type": "auto"}},
                                          "unit": "short"}, "overrides": ovs},
             "options": {"showHeader": True, "cellHeight": "sm",
                         "sortBy": [{"displayName": sort_by or columns[0][1], "desc": True}]},
             "transformations": [
                 {"id": "merge", "options": {}},
                 {"id": "filterFieldsByName", "options": {"include": {"names": sorted(keep)}}},
                 {"id": "organize", "options": {"renameByName": rename, "indexByName": order}},
             ]}
        return self._add(p, w, h)

    def logs(self, title, expr, w=24, h=10, desc=""):
        p = {"type": "logs", "title": title, "description": desc, "datasource": LOKI,
             "targets": [{"refId": "A", "datasource": LOKI, "expr": expr, "queryType": "range"}],
             "options": {"showTime": True, "wrapLogMessage": True, "sortOrder": "Descending",
                         "enableLogDetails": True, "prettifyLogMessage": False, "dedupStrategy": "none",
                         "showCommonLabels": False, "showLabels": False}}
        return self._add(p, w, h)

    def text(self, content, w=24, h=2):
        p = {"type": "text", "title": "", "options": {"mode": "markdown", "content": content},
             "transparent": True}
        return self._add(p, w, h)

    def build(self):
        inputs = [{"name": "DS_PROMETHEUS", "label": "Prometheus", "description": "Grafana Cloud Prometheus (Mimir)",
                   "type": "datasource", "pluginId": "prometheus", "pluginName": "Prometheus"}]
        requires = [{"type": "grafana", "id": "grafana", "name": "Grafana", "version": "10.0.0"},
                    {"type": "datasource", "id": "prometheus", "name": "Prometheus", "version": "1.0.0"}]
        if self.uses_loki:
            inputs.append({"name": "DS_LOKI", "label": "Loki", "description": "Grafana Cloud Logs (Loki)",
                           "type": "datasource", "pluginId": "loki", "pluginName": "Loki"})
            requires.append({"type": "datasource", "id": "loki", "name": "Loki", "version": "1.0.0"})
        return {
            "__inputs": inputs, "__requires": requires,
            "uid": self.uid, "title": self.title, "description": self.description,
            "tags": ["sona", "prd"], "timezone": "browser", "editable": True, "graphTooltip": 1,
            "time": {"from": self.time_from, "to": "now"}, "refresh": "1m", "schemaVersion": 39,
            "fiscalYearStartMonth": 0, "liveNow": False, "weekStart": "",
            "templating": {"list": self.variables}, "annotations": {"list": [restart_annotation()]},
            "links": [{"title": "SONA 대시보드", "type": "dashboards", "tags": ["sona"], "asDropdown": True,
                       "includeVars": False, "keepTime": True, "icon": "external link", "targetBlank": False}],
            "panels": self.panels,
        }


def restart_annotation():
    return {"name": "앱 재시작 (배포·롤백 포함)", "enable": False, "iconColor": "orange", "datasource": PROM,
            "expr": f"changes(process_start_time_seconds{{{P}}}[2m]) > 0", "step": "1m",
            "titleFormat": "앱 재시작", "textFormat": "배포·롤백·재시작으로 앱이 다시 시작됨"}


def inc(metric, sel="", rng="$__range"):
    return f"increase({metric}{{{P}{', ' + sel if sel else ''}}}[{rng}])"


def timing_log(saved):
    # "Review analysis timing: reviewId=9, pipeline=section, saved=false, totalMs=161, ..."
    return (f'{{{LOG}}} |= "Review analysis timing" '
            f'| regexp "pipeline=(?P<pipeline>[a-z-]+), saved=(?P<saved>[a-z]+), totalMs=(?P<totalMs>[0-9]+)" '
            f'| saved="{saved}"')


# ───────────────────────── 1. AI ─────────────────────────
def ai():
    b = Board("sona-ai", "SONA · AI 비용·품질",
              "GPT 사용량·비용·실패, 문서 분석·실험·수정 제안의 소요시간. p95 대신 실제 평균·최대", "now/d", uses_loki=True)
    b.row("GPT 사용량 (선택 기간)")
    b.stat("GPT 호출", [target(f"round(sum({inc('sona_llm_calls_seconds_count')})) or vector(0)", instant=True)],
           decimals=0, desc="모든 GPT 호출 수 (분석·실험·수정 제안)")
    b.stat("호출 실패", [target(f"round(sum({inc('sona_llm_calls_seconds_count', 'outcome=\"failure\"')})) or vector(0)", instant=True)],
           decimals=0, thresholds=steps(GREEN, 1, ORANGE, 10, RED), desc="타임아웃·429·5xx 등으로 실패한 GPT 호출")
    b.stat("실패율", [target(f"(sum({inc('sona_llm_calls_seconds_count', 'outcome=\"failure\"')}) or vector(0)) / sum({inc('sona_llm_calls_seconds_count')})", instant=True)],
           unit="percentunit", decimals=1, thresholds=steps(GREEN, 0.01, ORANGE, 0.05, RED))
    b.stat("입력 토큰", [target(f"sum({inc('sona_llm_tokens_total', 'type=\"input\"')}) or vector(0)", instant=True)],
           decimals=0, thresholds=steps(BLUE), desc="비용은 호출 수보다 토큰이 결정")
    b.stat("출력 토큰", [target(f"sum({inc('sona_llm_tokens_total', 'type=\"output\"')}) or vector(0)", instant=True)],
           decimals=0, thresholds=steps(BLUE))
    cost = (f"(sum({inc('sona_llm_tokens_total', 'type=\"input\"')}) * {LLM_PRICE_INPUT_PER_1M}"
            f" + sum({inc('sona_llm_tokens_total', 'type=\"output\"')}) * {LLM_PRICE_OUTPUT_PER_1M}) / 1e6 or vector(0)")
    b.stat("예상 비용", [target(cost, instant=True)],
           unit="currencyUSD", decimals=2, thresholds=steps(BLUE),
           desc=f"토큰 × 공시 단가로 계산한 추정치, 캐시 할인 미반영(상한). "
                f"gpt-6-luna 100만 토큰당 입력 ${LLM_PRICE_INPUT_PER_1M:.2f} / 출력 ${LLM_PRICE_OUTPUT_PER_1M:.2f}")

    b.row("문서 분석 (선택 기간, 로그의 실제 소요시간 totalMs 기준)")
    b.stat("분석 성공", [target(f'sum(count_over_time({timing_log("true")} [$__range])) or vector(0)', ds=LOKI, instant=True)],
           ds=LOKI, decimals=0, thresholds=steps(GREEN))
    b.stat("분석 실패", [target(f'sum(count_over_time({timing_log("false")} [$__range])) or vector(0)', ds=LOKI, instant=True)],
           ds=LOKI, decimals=0, thresholds=steps(GREEN, 1, RED), desc="0문항·AI 오류로 저장 못 한 분석. 원인은 로그 대시보드 '분석·실험 결과'")
    b.stat("성공 1건 평균", [target(f'avg_over_time({timing_log("true")} | unwrap totalMs [$__range]) by () / 1000', ds=LOKI, instant=True)],
           ds=LOKI, unit="suffix:초", decimals=0, thresholds=steps(GREEN, 240, ORANGE, 360, RED), desc="목표 4분(240초) 이내")
    b.stat("성공 1건 최대", [target(f'max_over_time({timing_log("true")} | unwrap totalMs [$__range]) by () / 1000', ds=LOKI, instant=True)],
           ds=LOKI, unit="suffix:초", decimals=0, thresholds=steps(GREEN, 240, ORANGE, 360, RED))
    stage_targets = []
    for i, (stage, name) in enumerate(STAGE_NAMES.items()):
        expr = (f"sum by (pipeline) ({inc('sona_analysis_stage_seconds_sum', f'outcome=\"success\", stage=\"{stage}\"')})"
                f" / sum by (pipeline) ({inc('sona_analysis_stage_seconds_count', f'outcome=\"success\", stage=\"{stage}\"')})")
        stage_targets.append(target(expr, chr(65 + i), legend=f"{name} · {{{{pipeline}}}}", instant=True))
    b.bars("단계별 평균 시간 (성공한 단계)", stage_targets, w=8, h=8, unit="s", decimals=1,
           desc="분석 한 번이 어느 단계에서 오래 걸리는지 (위에서부터 실행 순서)")
    b.ts("분석 1건 소요시간 (실행마다)",
         [target(f'max_over_time({timing_log("true")} | unwrap totalMs [5m]) by (pipeline) / 1000', legend="성공 · {{pipeline}}", ds=LOKI),
          target(f'max_over_time({timing_log("false")} | unwrap totalMs [5m]) by (pipeline) / 1000', ref="B", legend="실패 · {{pipeline}}", ds=LOKI)],
         w=8, h=8, unit="s", ds=LOKI, desc="점 하나가 분석 한 번",
         overrides=[{"matcher": {"id": "byRegexp", "options": "실패.*"},
                     "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": RED}},
                                    {"id": "custom.drawStyle", "value": "points"}, {"id": "custom.pointSize", "value": 8}]},
                    {"matcher": {"id": "byRegexp", "options": "성공.*"},
                     "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": GREEN}},
                                    {"id": "custom.drawStyle", "value": "points"}, {"id": "custom.pointSize", "value": 8}]}])
    b.ts("분석 GPT 호출 (프롬프트별, 10분 단위)",
         [target(f"sum by (prompt) (increase(sona_llm_calls_seconds_count{{{P}, prompt=~\"section_.*|review_.*\"}}[$__interval]))", legend="{{prompt}}")],
         w=8, h=8, bars=True, stack=True, interval="10m", decimals=0,
         overrides=[{"matcher": {"id": "byName", "options": k}, "properties": [{"id": "displayName", "value": v}]}
                    for k, v in PROMPT_NAMES.items()])

    b.row("실험 · 수정 제안 (선택 기간)")
    b.stat("실험 성공", [target(f"round(sum({inc('sona_experiment_runs_seconds_count', 'outcome=\"success\"')})) or vector(0)", instant=True)], decimals=0)
    b.stat("실험 실패", [target(f"round(sum({inc('sona_experiment_runs_seconds_count', 'outcome=\"failure\"')})) or vector(0)", instant=True)],
           decimals=0, thresholds=steps(GREEN, 1, RED))
    b.stat("실험 평균 시간", [target(f"sum({inc('sona_experiment_runs_seconds_sum', 'outcome=\"success\"')}) / sum({inc('sona_experiment_runs_seconds_count', 'outcome=\"success\"')})", instant=True)],
           unit="suffix:초", decimals=0, thresholds=steps(GREEN, 300, ORANGE, 600, RED), desc="페르소나 수에 따라 달라짐 (81명 기준 약 5분)")
    b.stat("실험 최대 시간", [target(f"max(max_over_time(sona_experiment_runs_seconds_max{{{P}, outcome=\"success\"}}[$__range]))", instant=True)],
           unit="suffix:초", decimals=0, thresholds=steps(GREEN, 300, ORANGE, 600, RED))
    b.stat("수정 제안 성공", [target(f"round(sum({inc('sona_llm_calls_seconds_count', 'prompt=\"revision_suggest\", outcome=\"success\"')})) or vector(0)", instant=True)],
           decimals=0, desc="수정 제안 GPT 호출 기준 (재시도 포함)")
    b.stat("수정 제안 실패", [target(f"round(sum({inc('sona_llm_calls_seconds_count', 'prompt=\"revision_suggest\", outcome=\"failure\"')})) or vector(0)", instant=True)],
           decimals=0, thresholds=steps(GREEN, 1, RED))

    b.row("프롬프트별 상세 (선택 기간)")
    cnt = "sona_llm_calls_seconds_count"
    b.table("프롬프트별 호출·실패·응답시간", [
        target(f"sum by (prompt) ({inc(cnt)})", "A", instant=True, fmt="table"),
        target(f"sum by (prompt) ({inc(cnt, 'outcome=\"failure\"')}) or (0 * sum by (prompt) ({inc(cnt)}))", "B", instant=True, fmt="table"),
        target(f"sum by (prompt) ({inc('sona_llm_calls_seconds_sum')}) / sum by (prompt) ({inc(cnt)})", "C", instant=True, fmt="table"),
        target(f"max by (prompt) (max_over_time(sona_llm_calls_seconds_max{{{P}}}[$__range]))", "D", instant=True, fmt="table"),
    ], columns=[("A", "호출", "short", 0), ("B", "실패", "short", 0), ("C", "평균 응답", "s", 1), ("D", "최대 응답", "s", 1)],
        key_cols=[("prompt", "작업")], key_mappings=PROMPT_NAMES, w=12, h=10, sort_by="호출",
        desc="같은 작업이 느려지거나 실패가 몰리면 여기서 보임")
    b.ts("토큰 (입력 / 출력, 10분 단위)",
         [target(f"sum by (type) (increase(sona_llm_tokens_total{{{P}}}[$__interval]))", legend="{{type}}")],
         w=12, h=10, bars=True, stack=True, interval="10m", decimals=0,
         overrides=[{"matcher": {"id": "byName", "options": "input"},
                     "properties": [{"id": "displayName", "value": "입력"}, {"id": "color", "value": {"mode": "fixed", "fixedColor": BLUE}}]},
                    {"matcher": {"id": "byName", "options": "output"},
                     "properties": [{"id": "displayName", "value": "출력"}, {"id": "color", "value": {"mode": "fixed", "fixedColor": ORANGE}}]}])
    return b.build()


# ───────────────────────── 2. 서비스 ─────────────────────────
def service():
    b = Board("sona-service", "SONA · 서비스 상태",
              "앱 상태, API 요청·오류·응답시간, RabbitMQ 큐 처리. 헬스체크·actuator 요청 제외", "now-6h")
    req = "http_server_requests_seconds_count"
    b.row("지금 상태")
    b.stat("앱", [target(f"max(up{{{P}}})", instant=True)], w=4,
           mappings=[{"type": "value", "options": {"0": {"text": "DOWN", "color": RED}, "1": {"text": "UP", "color": GREEN}}}],
           thresholds=steps(RED, 1, GREEN), color_mode="background")
    b.stat("재시작 (선택 기간)", [target(f"sum(changes(process_start_time_seconds{{{P}}}[$__range])) or vector(0)", instant=True)],
           w=4, decimals=0, thresholds=steps(GREEN, 1, YELLOW, 10, RED), desc="배포·롤백·설정 반영 재시작 포함. 배포할 때마다 1씩 늘어나는 게 정상")
    b.stat("요청 수", [target(f"round(sum(increase({req}{{{HTTP}}}[$__range])))", instant=True)], w=4, decimals=0, thresholds=steps(BLUE))
    b.stat("5xx", [target(f"round(sum(increase({req}{{{HTTP}, status=~\"5..\"}}[$__range]))) or vector(0)", instant=True)],
           w=4, decimals=0, thresholds=steps(GREEN, 1, RED), desc="서버 오류 응답 수")
    b.stat("4xx", [target(f"round(sum(increase({req}{{{HTTP}, status=~\"4..\"}}[$__range]))) or vector(0)", instant=True)],
           w=4, decimals=0, thresholds=steps(GREEN, 20, YELLOW), desc="로그인 만료·권한·입력 오류 등. 갑자기 늘면 front·server 계약 확인")
    b.stat("평균 응답시간", [target(f"sum(increase(http_server_requests_seconds_sum{{{HTTP}}}[$__range])) / sum(increase({req}{{{HTTP}}}[$__range]))", instant=True)],
           w=4, unit="s", decimals=0, thresholds=steps(GREEN, 1, ORANGE, 3, RED))

    b.row("추이")
    b.ts("분당 요청 · 오류", [
        target(f"sum(rate({req}{{{HTTP}}}[$__rate_interval])) * 60", legend="전체"),
        target(f"sum(rate({req}{{{HTTP}, status=~\"4..\"}}[$__rate_interval])) * 60", "B", legend="4xx"),
        target(f"sum(rate({req}{{{HTTP}, status=~\"5..\"}}[$__rate_interval])) * 60", "C", legend="5xx")],
        w=12, unit="reqpm", decimals=1,
        overrides=[{"matcher": {"id": "byName", "options": "5xx"}, "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": RED}}]},
                   {"matcher": {"id": "byName", "options": "4xx"}, "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": YELLOW}}]},
                   {"matcher": {"id": "byName", "options": "전체"}, "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": GREEN}}]}])
    b.ts("응답시간 (평균 · 가장 느린 요청)", [
        target(f"sum(rate(http_server_requests_seconds_sum{{{HTTP}}}[$__rate_interval])) / sum(rate({req}{{{HTTP}}}[$__rate_interval]))", legend="평균"),
        target(f"max(http_server_requests_seconds_max{{{HTTP}}})", "B", legend="가장 느린 요청")],
        w=12, unit="s", desc="가장 느린 요청이 30초에 가까우면 CloudFront 504 위험",
        overrides=[{"matcher": {"id": "byName", "options": "가장 느린 요청"}, "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": ORANGE}}]}])

    b.row("API별 (선택 기간)")
    b.table("API별 요청·오류·응답시간", [
        target(f"sum by (method, uri) (increase({req}{{{HTTP}}}[$__range]))", "A", instant=True, fmt="table"),
        target(f"sum by (method, uri) (increase({req}{{{HTTP}, status=~\"4..\"}}[$__range])) or (0 * sum by (method, uri) (increase({req}{{{HTTP}}}[$__range])))", "B", instant=True, fmt="table"),
        target(f"sum by (method, uri) (increase({req}{{{HTTP}, status=~\"5..\"}}[$__range])) or (0 * sum by (method, uri) (increase({req}{{{HTTP}}}[$__range])))", "C", instant=True, fmt="table"),
        target(f"sum by (method, uri) (increase(http_server_requests_seconds_sum{{{HTTP}}}[$__range])) / sum by (method, uri) (increase({req}{{{HTTP}}}[$__range]))", "D", instant=True, fmt="table"),
        target(f"max by (method, uri) (max_over_time(http_server_requests_seconds_max{{{HTTP}}}[$__range]))", "E", instant=True, fmt="table"),
    ], columns=[("A", "요청", "short", 0), ("B", "4xx", "short", 0), ("C", "5xx", "short", 0), ("D", "평균", "s", None), ("E", "최대", "s", None)],
        key_cols=[("method", "메서드"), ("uri", "API")], h=10, sort_by="요청",
        overrides=[{"matcher": {"id": "byName", "options": "5xx"},
                    "properties": [{"id": "custom.cellOptions", "value": {"type": "color-text"}},
                                   {"id": "thresholds", "value": steps(GREEN, 1, RED)}]},
                   {"matcher": {"id": "byName", "options": "메서드"}, "properties": [{"id": "custom.width", "value": 80}]}])

    b.row("작업 큐 (RabbitMQ, 선택 기간)")
    lis = "spring_rabbitmq_listener_seconds"
    b.table("큐별 처리", [
        target(f"sum by (queue) (increase({lis}_count{{{P}}}[$__range]))", "A", instant=True, fmt="table"),
        target(f"sum by (queue) (increase({lis}_sum{{{P}}}[$__range])) / sum by (queue) (increase({lis}_count{{{P}}}[$__range]))", "B", instant=True, fmt="table"),
        target(f"max by (queue) (max_over_time({lis}_max{{{P}}}[$__range]))", "C", instant=True, fmt="table"),
    ], columns=[("A", "처리 건수", "short", 0), ("B", "평균 처리시간", "s", 0), ("C", "최대 처리시간", "s", 0)],
        key_cols=[("queue", "큐")], w=12, h=7, sort_by="처리 건수",
        key_mappings={"sona.review-analysis.run": "문서 분석", "sona.experiment.run": "실험", "sona.revision.run": "수정 제안"},
        desc="큐에서 꺼내 끝낼 때까지 걸린 시간 = 작업 1건 시간")
    b.stat("발행 실패", [target(f"round(sum(increase(rabbitmq_failed_to_publish_total{{{P}}}[$__range]))) or vector(0)", instant=True)],
           w=3, h=7, decimals=0, thresholds=steps(GREEN, 1, RED), desc="작업을 큐에 못 넣은 횟수. DB 상태 기반으로 다시 발행됨")
    b.stat("거절", [target(f"round(sum(increase(rabbitmq_rejected_total{{{P}}}[$__range]))) or vector(0)", instant=True)],
           w=3, h=7, decimals=0, thresholds=steps(GREEN, 1, ORANGE), desc="처리 중 예외로 거절된 메시지. 3번 넘으면 .dead 큐로")
    b.stat("재전달", [target(f"round(sum(increase(rabbitmq_requeued_total{{{P}}}[$__range]))) or vector(0)", instant=True)],
           w=3, h=7, decimals=0, thresholds=steps(GREEN, 1, ORANGE))
    b.stat("브로커 연결", [target(f"sum(rabbitmq_connections{{{P}}})", instant=True)],
           w=3, h=7, decimals=0, thresholds=steps(RED, 1, GREEN), desc="0이면 RabbitMQ 연결 끊김")
    return b.build()


# ───────────────────────── 3. 시스템 ─────────────────────────
def system():
    b = Board("sona-system", "SONA · 시스템",
              "EC2 자원, JVM, 작업 스레드 풀, DB 커넥션", "now-6h")
    cpu = f"100 * (1 - avg(rate(node_cpu_seconds_total{{{NODE}, mode=\"idle\"}}[$__rate_interval])))"
    mem = f"100 * (1 - sum(node_memory_MemAvailable_bytes{{{NODE}}}) / sum(node_memory_MemTotal_bytes{{{NODE}}}))"
    disk = (f"100 * (1 - node_filesystem_avail_bytes{{{NODE}, mountpoint=\"/\", fstype!~\"tmpfs|overlay\"}}"
            f" / node_filesystem_size_bytes{{{NODE}, mountpoint=\"/\", fstype!~\"tmpfs|overlay\"}})")
    heap = (f"100 * sum(jvm_memory_used_bytes{{{P}, area=\"heap\"}})"
            f" / sum(jvm_memory_max_bytes{{{P}, area=\"heap\"}} > 0)")
    pct = steps(GREEN, 70, ORANGE, 85, RED)
    b.row("지금 상태 (EC2 t3.medium 1대)")
    b.stat("CPU", [target(cpu)], w=6, unit="percent", decimals=1, thresholds=pct, graph=True)
    b.stat("메모리", [target(mem)], w=6, unit="percent", decimals=1, thresholds=pct, graph=True)
    b.stat("디스크 (/)", [target(disk)], w=6, unit="percent", decimals=1, thresholds=pct, graph=True)
    b.stat("JVM 힙", [target(heap)], w=6, unit="percent", decimals=1, thresholds=pct, graph=True)

    b.row("추이")
    b.ts("CPU · 메모리", [target(cpu, legend="CPU"), target(mem, "B", legend="메모리")], w=12, unit="percent",
         overrides=[{"matcher": {"id": "byName", "options": "CPU"}, "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": BLUE}}]},
                    {"matcher": {"id": "byName", "options": "메모리"}, "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": "purple"}}]}])
    b.ts("JVM 힙 (사용 / 최대)", [
        target(f"sum(jvm_memory_used_bytes{{{P}, area=\"heap\"}})", legend="사용"),
        target(f"sum(jvm_memory_max_bytes{{{P}, area=\"heap\"}} > 0)", "B", legend="최대")], w=12, unit="bytes",
        overrides=[{"matcher": {"id": "byName", "options": "최대"},
                    "properties": [{"id": "custom.lineStyle", "value": {"fill": "dash", "dash": [10, 10]}},
                                   {"id": "custom.fillOpacity", "value": 0}, {"id": "color", "value": {"mode": "fixed", "fixedColor": RED}}]}])

    b.row("작업 스레드 풀 (동시에 도는 작업 수)")
    pools = 'name=~"personaExecutor|experimentExecutor|reviewAnalysisExecutor"'
    pool_names = [{"matcher": {"id": "byName", "options": k}, "properties": [{"id": "displayName", "value": v}]}
                  for k, v in {"personaExecutor": "페르소나", "experimentExecutor": "실험", "reviewAnalysisExecutor": "문서 분석"}.items()]
    b.ts("일하는 스레드", [target(f"max by (name) (executor_active_threads{{{P}, {pools}}})", legend="{{name}}")],
         w=8, decimals=0, overrides=pool_names, desc="페르소나가 최대치(지금 4)에 붙어 있으면 실험 속도의 병목")
    b.ts("대기 중인 작업", [target(f"max by (name) (executor_queued_tasks{{{P}, {pools}}})", legend="{{name}}")],
         w=8, decimals=0, overrides=pool_names, desc="스레드가 모자라 줄 서 있는 작업 수 (81명 실험이면 페르소나가 크게 쌓임)")
    b.bars("스레드 최대치 (설정값)",
           [target(f"max(executor_pool_max_threads{{{P}, name=\"{k}\"}})", chr(65 + i), legend=v, instant=True)
            for i, (k, v) in enumerate({"personaExecutor": "페르소나", "experimentExecutor": "실험", "reviewAnalysisExecutor": "문서 분석"}.items())],
           w=8, h=8, decimals=0, desc="코드·설정으로 정한 동시 실행 상한")

    b.row("DB 커넥션 (Hikari)")
    b.ts("커넥션 (사용 중 · 대기 · 최대)", [
        target(f"sum(hikaricp_connections_active{{{P}}})", legend="사용 중"),
        target(f"sum(hikaricp_connections_pending{{{P}}})", "B", legend="대기"),
        target(f"sum(hikaricp_connections_max{{{P}}})", "C", legend="최대")], w=16, decimals=0,
        overrides=[{"matcher": {"id": "byName", "options": "대기"}, "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": RED}}]},
                   {"matcher": {"id": "byName", "options": "최대"},
                    "properties": [{"id": "custom.lineStyle", "value": {"fill": "dash", "dash": [10, 10]}}, {"id": "custom.fillOpacity", "value": 0}]}],
        desc="대기가 0보다 크면 커넥션 부족")
    b.stat("커넥션 타임아웃 (선택 기간)", [target(f"round(sum(increase(hikaricp_connections_timeout_total{{{P}}}[$__range]))) or vector(0)", instant=True)],
           w=8, h=8, decimals=0, thresholds=steps(GREEN, 1, RED), desc="커넥션을 못 얻어 실패한 횟수")
    return b.build()


# ───────────────────────── 4. 업무 현황 ─────────────────────────
def business():
    b = Board("sona-business", "SONA · 업무 현황",
              "검수 단계별 건수와 오늘 처리한 분석·실험·수정 제안 건수 (관리자 화면 대체)", "now/d", uses_loki=True)
    b.row("오늘 처리 (선택 기간)")
    b.stat("문서 분석 성공", [target(f'sum(count_over_time({timing_log("true")} [$__range])) or vector(0)', ds=LOKI, instant=True)],
           ds=LOKI, decimals=0)
    b.stat("문서 분석 실패", [target(f'sum(count_over_time({timing_log("false")} [$__range])) or vector(0)', ds=LOKI, instant=True)],
           ds=LOKI, decimals=0, thresholds=steps(GREEN, 1, RED))
    b.stat("실험 시작", [target(f"round(sum({inc('sona_experiment_started_total')})) or vector(0)", instant=True)], decimals=0, thresholds=steps(BLUE))
    b.stat("실험 성공", [target(f"round(sum({inc('sona_experiment_runs_seconds_count', 'outcome=\"success\"')})) or vector(0)", instant=True)], decimals=0)
    b.stat("실험 실패", [target(f"round(sum({inc('sona_experiment_runs_seconds_count', 'outcome=\"failure\"')})) or vector(0)", instant=True)],
           decimals=0, thresholds=steps(GREEN, 1, RED))
    b.stat("수정 제안 요청", [target(f"round(sum(increase(http_server_requests_seconds_count{{{P}, method=\"POST\", uri=~\".*/revision\", status=~\"2..\"}}[$__range]))) or vector(0)", instant=True)],
           decimals=0, thresholds=steps(BLUE), desc="수정 제안 POST 접수 수")

    b.row("검수 진행 현황 (지금)")
    stage_map = {"DOC_UPLOAD": "01 문서 등록", "ANALYZING": "02 분석 중", "QUESTION_SELECT": "03 질문 선택",
                 "ANSWER_APPROVE": "04 정답 승인", "PERSONA_SELECT": "05 페르소나 선택", "EXPERIMENT": "06 실험 중",
                 "REPORT": "07 리포트", "REVISION": "08 수정 제안", "REUPLOAD": "09 수정본 등록", "COMPLETED": "10 완료"}
    b.bars("단계별 검수 건수",
           [target(f"sum(sona_review_stage{{{P}, stage=\"{k}\"}}) or vector(0)", chr(65 + i), legend=v, instant=True)
            for i, (k, v) in enumerate(stage_map.items())],
           w=10, h=10, decimals=0, desc="1분마다 집계. 진행 중 검수는 현재 단계, 끝난 검수는 완료")
    b.ts("하루 처리량 (1시간 단위)", [
        target(f"round(sum(increase(sona_experiment_runs_seconds_count{{{P}}}[$__interval])))", legend="실험"),
        target(f"round(sum(increase(spring_rabbitmq_listener_seconds_count{{{P}, queue=\"sona.review-analysis.run\"}}[$__interval])))", "B", legend="문서 분석"),
        target(f"round(sum(increase(spring_rabbitmq_listener_seconds_count{{{P}, queue=\"sona.revision.run\"}}[$__interval])))", "C", legend="수정 제안")],
        w=14, h=10, bars=True, interval="1h", decimals=0, desc="큐에서 처리한 건수 (실패 포함)")
    return b.build()


# ───────────────────────── 5. 로그 ─────────────────────────
def logs():
    b = Board("sona-logs", "SONA · 로그",
              "ERROR / WARN 로그, 분석·실험 결과 로그, requestId 로 요청 추적. PDF 글꼴 경고는 숨김", "now-3h", uses_loki=True)
    b.variables = [{"type": "textbox", "name": "requestId", "label": "requestId", "query": "", "current": {"text": "", "value": ""},
                    "description": "화면 오류의 X-Request-Id 나 로그의 requestId 를 붙여 넣기"}]
    b.row("양")
    p = b.ts("로그 양 (level별, 5분)", [target(f'sum by (level) (count_over_time({{{LOG}, level=~"ERROR|WARN|INFO"}} !~ "{NOISE}" [$__interval]))', legend="{{level}}", ds=LOKI)],
             w=24, h=6, bars=True, stack=True, ds=LOKI, interval="5m", decimals=0,
             overrides=[{"matcher": {"id": "byName", "options": n}, "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": c}}]}
                        for n, c in (("ERROR", RED), ("WARN", ORANGE), ("INFO", "green"))])
    fmt = '| json | line_format "{{.log_level}} [{{.log_logger}}] {{.message}}{{ if .requestId }}  requestId={{.requestId}}{{ end }}"'
    b.row("문제")
    b.logs("ERROR", f'{{{LOG}, level="ERROR"}} {fmt}', w=12, h=12)
    b.logs("WARN (PDF 글꼴 경고 제외)", f'{{{LOG}, level="WARN"}} !~ "{NOISE}" {fmt}', w=12, h=12)
    b.row("분석 · 실험 결과")
    b.logs("분석 · 실험 결과",
           f'{{{LOG}}} |~ "Review analysis (timing|saved|rejected)|Review section analysis|Section scope|Section fallback|실험 완료|실험 실패" !~ "{NOISE}" {fmt}',
           h=10, desc="분석 1건 소요시간(totalMs)·문항 수·실패 단계와 이유, 실험 완료/실패")
    b.row("요청 추적")
    b.logs("requestId = $requestId", f'{{{LOG}}} |= "$requestId" | json | requestId != "" | requestId = "$requestId" | line_format "{{{{.log_level}}}} [{{{{.log_logger}}}}] {{{{.message}}}}"',
           h=10, desc="위 requestId 칸에 값을 넣으면 그 요청의 로그만")
    return b.build()


BOARDS = {"sona-ai": ai, "sona-service": service, "sona-system": system, "sona-business": business, "sona-logs": logs}


def deployable(board, prom_uid, loki_uid):
    text = json.dumps(board, ensure_ascii=False)
    text = text.replace("${DS_PROMETHEUS}", prom_uid).replace("${DS_LOKI}", loki_uid)
    d = json.loads(text)
    d.pop("__inputs", None)
    d.pop("__requires", None)
    return d


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description="SONA Grafana 대시보드 JSON 생성")
    ap.add_argument("--out", type=Path, default=Path(__file__).resolve().parent, help="repo 형식 JSON 을 쓸 폴더 (기본: 이 파일 폴더)")
    ap.add_argument("--deploy", type=Path, help="데이터소스 uid 를 넣은 사본을 쓸 폴더 (저장소 밖)")
    ap.add_argument("--prom-uid", help="--deploy 때 Prometheus 데이터소스 uid")
    ap.add_argument("--loki-uid", help="--deploy 때 Loki 데이터소스 uid")
    args = ap.parse_args()
    if args.deploy and not (args.prom_uid and args.loki_uid):
        ap.error("--deploy 에는 --prom-uid 와 --loki-uid 가 필요합니다")
    args.out.mkdir(parents=True, exist_ok=True)
    if args.deploy:
        args.deploy.mkdir(parents=True, exist_ok=True)
    for uid, fn in BOARDS.items():
        board = fn()
        path = args.out / f"{uid}.json"
        path.write_text(json.dumps(board, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
        if args.deploy:
            dep = deployable(board, args.prom_uid, args.loki_uid)
            (args.deploy / f"{uid}.json").write_text(json.dumps(dep, ensure_ascii=False), encoding="utf-8")
        n = sum(1 for p in board["panels"] if p["type"] != "row")
        print(uid, "panels", n, "bytes", path.stat().st_size)
