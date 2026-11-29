"""설명서 수정안 만들기 (기능 9 재현, 2026-11-29).

페르소나·문제는 그대로 두고 설명서 글만 고친다. 고치는 범위는 정답률이 낮은 문항의 근거가 들어 있는 특약 구간뿐.
수정 규칙은 실험 전에 고정한다 (REVISE_RULES). 수정안을 본 뒤 규칙이나 읽기 가중치를 바꾸지 않는다.

코드 확인 (하나라도 어기면 다시 만든다, 최대 5번):
  - 원래 구간의 숫자(단위 포함)가 수정안에 모두 남아 있다 (사실을 지우지 않음)
  - 수정안에 원래 구간에 없던 숫자가 없다 (사실을 더하지 않음)
  - 문항의 내용 단위 정규식(facts.json units)이 수정안에서도 걸리고, 정답 숫자가 나오는 모든 문장에 걸린다
    (그래야 '내용을 통째로 놓치는' 장치가 수정 전과 똑같이 작동한다)

실행: python scripts/revise_doc.py --src wc_rag4 --dst wc_rag4_rev --base luna_m11_age
"""

import argparse
import collections
import json
import re
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
sys.path.insert(0, str(HERE))


def load(name, file):
    import importlib.util
    spec = importlib.util.spec_from_file_location(name, HERE / file)
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


# 고정 규칙 — 근거: 금융위원회·금융감독원 '금융상품 설명서 개선' 방향(핵심 정보 앞에, 쉬운 말, 중요 사항 강조, 짧은 문장)
REVISE_RULES = """1. 사실(숫자·기간·비율·금액·조건·대상·예외)은 바꾸거나 더하거나 빼지 않습니다. 표현만 고칩니다.
2. 이 구간에서 소비자가 오해한 핵심 한도·예외는 구간 맨 앞에 '⚠️ 꼭 확인하세요:' 로 시작하는 짧은 문장으로 먼저 알립니다.
3. 괄호나 ※ 주석 안에 숨어 있는 중요한 예외·한도는 본문 문장으로 꺼냅니다.
4. 한 문장은 60자 안팎으로 짧게 나눕니다.
5. 어려운 보험 용어는 그대로 두되, 바로 뒤에 쉬운 말 풀이를 붙여도 됩니다.
6. [그대로 둘 문구]에 있는 문구는 글자 그대로 남기고, 그 사실을 말하는 문장에는 반드시 그 문구를 넣습니다.
7. 표·숫자 나열은 줄을 바꿔 정리해도 되지만 숫자는 그대로 둡니다.
8. '⚠️ 꼭 확인하세요:' 한 줄에는 한도·예외 하나(한 가지 사실)만 씁니다. 알릴 한도가 여러 개면 경고 줄을 나눕니다."""
# 규칙 8 (2026-11-29, 사용자 결정): wc_rag4_rev 에서 60일·365일을 한 경고문에 같이 넣었더니 365일 문항의 중 정답률이 71 → 46 으로 떨어짐
# 규칙 9 (2026-11-29, 사용자 결정, --max-warn 을 줄 때만): 실제 설명서에 경고를 남발할 수 없으므로, 경고 줄은 문서 전체에서
#   중·하가 가장 많이 틀린 K개 문항에만 쓴다. 나머지 문항은 규칙 3~7(본문으로 꺼내기·짧은 문장 등)로만 고친다.
RULE9 = """
9. '⚠️ 꼭 확인하세요:' 경고 줄은 [경고 줄을 쓸 문항]에 있는 문항에만, 문항마다 한 줄씩 씁니다.
   그 밖의 문항은 경고 줄 없이 규칙 3~7로만 고칩니다. 목록이 '(없음)'이면 이 구간에는 경고 줄을 쓰지 않습니다."""

PROMPT = """보험 상품설명서의 한 구간을 소비자가 덜 오해하도록 고쳐 쓰세요.

[규칙]
{rules}

[가상 소비자 테스트에서 드러난 오해 — 이 구간 관련]
{misreads}

[그대로 둘 문구 (정규식)]
{anchors}
{warn_block}
[원래 구간]
{section}

고친 구간 전체를 revised 에 쓰세요. 구간 밖 내용은 쓰지 마세요."""

SCHEMA = {"type": "object", "properties": {"revised": {"type": "string"}, "changes": {"type": "array", "items": {"type": "string"}}},
          "required": ["revised", "changes"], "additionalProperties": False}

NUM = re.compile(r"\d[\d,.]*\s?(?:%|일|년|세|회|개월|만원|원|차년도|배)")


def nums(t):
    # PDF 변환에서 '10회'가 '10.회'처럼 깨진 경우는 같은 숫자로 본다
    return collections.Counter(re.sub(r"\.(?=\D)", "", re.sub(r"\s+", "", x)) for x in NUM.findall(t))


def sections(doc):
    """'-. 무배당' 머리 줄 단위로 나눈다 (구간 = 특약 하나)."""
    lines = doc.split("\n")
    idx = [i for i, ln in enumerate(lines) if re.match(r"^-\. 무배당", ln)] + [len(lines)]
    out = []
    for a, b in zip(idx, idx[1:]):
        # 다음 큰 장(예: '5. 해약환급금에 관한 사항')이 나오면 거기서 끊는다
        end = next((j for j in range(a + 1, b) if re.match(r"^\d+\. [가-힣]", lines[j]) and "해약환급금에 관한" in lines[j]), b)
        out.append((a, end, "\n".join(lines[a:end])))
    return lines, out


def check(orig, rev, facts, warn_ids=None):
    errs = []
    if warn_ids is not None:
        # 규칙 9 확인: 경고 줄은 허용된 문항에만, 그 수를 넘지 않게
        wl = [ln for ln in rev.split("\n") if "⚠️" in ln]
        if len(wl) > len(warn_ids):
            errs.append(f"경고 줄이 {len(wl)}개 — 이 구간은 {len(warn_ids)}개까지 (규칙 9)")
        for ln in wl:
            hit = {f["fact_id"] for f in facts
                   if any(re.search(rx, ln) for rx in f["units"]) or re.sub(r"\s+", "", f["correct"]) in re.sub(r"\s+", "", ln)}
            if hit - set(warn_ids):
                errs.append(f"경고 줄을 쓰면 안 되는 문항 {sorted(hit - set(warn_ids))} (규칙 9): {ln.strip()[:50]}")
    o, r = nums(orig), nums(rev)
    lost = [k for k in o if r[k] == 0]
    added = [k for k in r if o[k] == 0]
    if lost:
        errs.append(f"사라진 숫자 {lost}")
    if added:
        errs.append(f"새로 생긴 숫자 {added}")
    for ln in rev.split("\n"):
        if "⚠️" not in ln:
            continue
        # 규칙 8 확인: 경고 줄 하나에 '문항 하나의 사실'만. 문구나 정답 숫자가 걸리는 문항이 2개 이상이면 거절
        # (유방암 '180일 이전이면 10%' 처럼 한 사실 안의 조건·금액 숫자 두 개는 허용)
        hit = {f["fact_id"] for f in facts
               if any(re.search(rx, ln) for rx in f["units"]) or re.sub(r"\s+", "", f["correct"]) in re.sub(r"\s+", "", ln)}
        if len(hit) > 1:
            errs.append(f"경고 줄에 사실이 여러 개 {sorted(hit)} (규칙 8): {ln.strip()[:50]}")
    for f in facts:
        for rx in f["units"]:
            if not re.search(rx, rev):
                errs.append(f"{f['fact_id']} 문구 사라짐 {rx}")
        ans = re.sub(r"\s+", "", f["correct"])
        for s in re.split(r"(?<=[.다요])\s+|\n", rev):
            if ans and ans in re.sub(r"\s+", "", s) and not any(re.search(rx, s) for rx in f["units"]):
                errs.append(f"{f['fact_id']} 정답 숫자가 문구 없이 나옴: {s.strip()[:40]}")
    return errs


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", default="wc_rag4")
    ap.add_argument("--dst", default="wc_rag4_rev")
    ap.add_argument("--base", default="luna_m11_age")
    ap.add_argument("--limit", type=float, default=0.8)  # 중 또는 하 정답률이 이 값 미만인 문항을 고친다
    ap.add_argument("--max-warn", type=int, default=0)  # 규칙 9: 경고 줄을 쓸 문항 수 (0 = 제한 없음, 규칙 1~8만)
    a = ap.parse_args()
    bm = load("b_modu_style", "b_modu_style.py")
    t = load("c_tune", "c_tune.py")
    people = {p["person_id"]: p for p in t.bm.people()}
    src = ROOT / "results_valid" / a.src
    doc = (src / "document.txt").read_text(encoding="utf-8")
    facts = json.loads((src / "facts.json").read_text(encoding="utf-8"))
    opts = {o["fact_id"]: {x["key"]: x for x in o["options"]} for o in json.loads((src / "options.json").read_text(encoding="utf-8"))}
    ans = [json.loads(l) for l in (src / a.base / "answers.jsonl").read_text(encoding="utf-8").splitlines() if l.strip()]

    stat = {}
    for f in facts:
        k = f["fact_id"]
        acc = {L: sum(x["correct"] for r in ans if people[r["person_id"]]["knowledge"] == L for x in r["grades"] if x["fact_id"] == k)
               / max(1, sum(1 for r in ans if people[r["person_id"]]["knowledge"] == L)) for L in "상중하"}
        picks = collections.Counter(x["choice"] for r in ans for x in r["grades"] if x["fact_id"] == k)
        stat[k] = (acc, picks)
        f["correct"] = next(o["text"] for o in opts[k].values() if o["correct"])
    weak = [f for f in facts if min(stat[f["fact_id"]][0]["중"], stat[f["fact_id"]][0]["하"]) < a.limit]
    rules = REVISE_RULES + (RULE9 if a.max_warn else "")
    # 규칙 9: 중·하 평균 정답률이 가장 낮은 K개 문항만 경고 줄 허용
    warn_all = ({f["fact_id"] for f in sorted(weak, key=lambda f: (stat[f["fact_id"]][0]["중"] + stat[f["fact_id"]][0]["하"]) / 2)
                 [:a.max_warn]} if a.max_warn else None)
    if warn_all is not None:
        print("경고 줄 허용 문항:", sorted(warn_all))

    lines, secs = sections(doc)
    log, new_lines, cur = [], [], 0
    for s_from, s_to, text in secs:
        # 문구와 정답 숫자가 둘 다 이 구간에 있어야 이 구간의 문항 ('최고한도로 합니다'는 여러 특약에 나온다)
        compact = re.sub(r"\s+", "", text)
        fs = [f for f in weak if any(re.search(rx, text) for rx in f["units"]) and re.sub(r"\s+", "", f["correct"]) in compact]
        new_lines += lines[cur:s_from]
        cur = s_to
        if not fs:
            new_lines += lines[s_from:s_to]
            continue
        mis = "\n".join(
            f"- 질문: {f['question']} / 정답: {f['correct']} / 정답률 상 {stat[f['fact_id']][0]['상']:.0%} · 중 {stat[f['fact_id']][0]['중']:.0%} · 하 {stat[f['fact_id']][0]['하']:.0%}"
            f" / 고른 보기: " + ", ".join(f"{opts[f['fact_id']][kk]['text']}{'(정답)' if opts[f['fact_id']][kk]['correct'] else ''} {n}명"
                                     for kk, n in stat[f["fact_id"]][1].most_common()) for f in fs)
        anchors = "\n".join(f"- {rx}" for f in fs for rx in f["units"])
        warn_ids = None if warn_all is None else [f["fact_id"] for f in fs if f["fact_id"] in warn_all]
        warn_block = ("" if warn_ids is None else "\n[경고 줄을 쓸 문항]\n" + (
            "\n".join(f"- {f['question']} (정답 {f['correct']})" for f in fs if f["fact_id"] in warn_ids) or "(없음)") + "\n")
        rev, errs = None, []
        for attempt in range(5):  # 최대 5번
            extra = ("" if not errs else "\n\n[이전 수정안의 문제 — 고쳐서 다시 쓰세요]\n" + "\n".join(errs))
            out = bm.call_json(PROMPT.format(rules=rules, misreads=mis, anchors=anchors, warn_block=warn_block, section=text) + extra,
                               f"revise:{a.dst}:{s_from}:{attempt}", SCHEMA, thinking="adaptive", effort="medium", max_tokens=6000)
            errs = check(text, out["revised"], fs, warn_ids)
            if not errs:
                rev = out
                break
            print(f"  [{s_from}] {attempt + 1}번째 수정안 거절: {errs}")
        if rev is None:
            print(f"  [{s_from}] 수정 실패 — 원문 유지")
            new_lines += lines[s_from:s_to]
            log.append({"section_start": s_from, "facts": [f["fact_id"] for f in fs], "status": "failed", "errors": errs})
            continue
        new_lines += rev["revised"].split("\n")
        log.append({"section_start": s_from, "facts": [f["fact_id"] for f in fs], "status": "ok", "changes": rev["changes"],
                    "before": text, "after": rev["revised"]})
        print(f"[{s_from}] {[f['fact_id'] for f in fs]} 수정 완료: {rev['changes']}")
    new_lines += lines[cur:]

    dst = ROOT / "results_valid" / a.dst
    dst.mkdir(parents=True, exist_ok=True)
    for name in ("facts.json", "options.json", "guess.json", "terms.json", "questions_raw.json"):  # 문제·보기·찍기 결과는 그대로
        shutil.copy(src / name, dst / name)
    (dst / "document.txt").write_text("\n".join(new_lines), encoding="utf-8")
    (dst / "revision_log.json").write_text(json.dumps({"rules": rules, "base_run": a.base, "src": a.src,
                                                       "warn_facts": sorted(warn_all) if warn_all is not None else None,
                                                       "sections": log},
                                                      ensure_ascii=False, indent=1), encoding="utf-8")
    print("원문", len(doc), "자 → 수정본", len("\n".join(new_lines)), "자")


if __name__ == "__main__":
    main()
