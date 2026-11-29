"""NVIDIA Nemotron-Personas-Korea 에서 가상고객 72명 뽑기 (2026-11-29, 사용자 결정).

원자료: huggingface.co/datasets/nvidia/Nemotron-Personas-Korea (CC BY 4.0), 파일 1개(train-00000-of-00009, 약 11만 명)만 사용.
        data/raw/nemotron/ 에 둔다 (커밋 안 함).

설계 (기존 72명과 같은 칸 구조):
  - 나이대 3개(20·40·60대) × 금융지식 3단계(상·중·하) × 8명. 성향은 칸마다 반반.
  - 나이대마다 24명을 무작위로 뽑는다 → 학력·직업·가족 형태는 데이터셋(통계청 기준) 분포 그대로 들어온다.
  - 개인 금융지식 점수 = 나이대 금융지식 점수 + 학력 보정 + 개인차
      나이대 금융지식: 2024 전국민 금융이해력 조사 (20대 73.3 · 40대 76.6 · 60대 71.1)
      학력 보정: 같은 조사 학력별 종합 점수 - 전체 65.7 (고졸 미만 59.0 → -6.7 · 고졸 64.5 → -1.2 · 대졸 이상 68.0 → +2.3)
      개인차: 정규분포 표준편차 12 (가정값 — 근거 없음)
    나이대 안에서 이 점수 순위로 상위 8명 = 상, 다음 8명 = 중, 나머지 = 하.
  - 꼼꼼함: 기존과 같음 (나이대 평균 20대 0.473 · 40대 0.598 · 60대 0.460, ±0.15 균등)
  - fin_score 는 c_tune 의 fin_adjust 가 켜져 있으면 '내용을 볼 확률'에 (점수 - 단계 평균)/100 만큼 더해진다 (가정값, ±0.1 안팎).

배경 문장은 데이터셋의 한 줄 소개(persona)만 쓴다. 긴 서술형 프로필은 화면·리포트 표시용으로만 저장하고 프롬프트에는 넣지 않는다.
실행: python scripts/build_nemotron_personas.py        (72명, 나이 × 금융지식)
      python scripts/build_nemotron_personas.py --81  (81명, 나이 × 가구 형태 × 금융지식)
"""

import collections
import csv
import hashlib
import json
import random
import re
import sys
from pathlib import Path

import pyarrow.parquet as pq

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "data" / "raw" / "nemotron" / "train-00000-of-00009.parquet"
OUT = ROOT / "data" / "personas_nemotron.csv"
SHOW = ROOT / "data" / "raw" / "nemotron" / "profiles_72.json"  # 서술형 프로필 (표시용, 커밋 안 함)

AGES = {"20대": (20, 29), "40대": (40, 49), "60대": (60, 69)}
AGE_KNOW = {"20대": 73.3, "40대": 76.6, "60대": 71.1}
EDU_DELTA = {"무학": -6.7, "초등학교": -6.7, "중학교": -6.7, "고등학교": -1.2,
             "2~3년제 전문대학": 2.3, "4년제 대학교": 2.3, "대학원": 2.3}
NOISE_SD = 12.0
DILIGENCE = {"20대": 0.473, "40대": 0.598, "60대": 0.460}
PER_LEVEL = 8
SEED = 20261129

COLS = ["uuid", "sex", "age", "marital_status", "family_type", "housing_type", "education_level", "bachelors_field",
        "occupation", "province", "district", "persona", "professional_persona", "family_persona", "cultural_background"]
FIELDS = ["person_id", "age_group", "age", "path", "band", "score", "diligence", "knowledge", "disposition", "seed",
          "backstory", "backstory_banned_hits", "fin_score", "name", "sex", "education", "occupation", "family_type",
          "marital_status", "region", "uuid"]


def edu_group(e):
    return "고졸 미만" if EDU_DELTA.get(e, 0) < -5 else "고졸" if e == "고등학교" else "대졸 이상"


def household(ft):
    """가구 형태 39종 → 3그룹 (2026-11-29, 81명 설계)."""
    if ft.startswith("혼자 거주"):
        return "1인 가구"
    if "자녀" in ft:
        return "자녀 있는 가구"
    return "그 외 가족 동거"


def main81():
    """나이 3 × 가구 형태 3 × 금융지식 3 = 27칸, 칸마다 3명 → 81명 (data/personas_nemotron81.csv).
    나이 × 가구 칸마다 9명을 무작위로 뽑고, 그 안에서 금융지식 점수 순위로 상·중·하 3명씩. 가구 형태는 점수에 쓰지 않는다 (분류용)."""
    rows = pq.read_table(SRC, columns=COLS).to_pylist()
    rng = random.Random(SEED + 81)
    people, shows = [], {}
    for g, (lo, hi) in AGES.items():
        n = 0
        for hh in ("1인 가구", "그 외 가족 동거", "자녀 있는 가구"):
            pool = [r for r in rows if lo <= r["age"] <= hi and household(r["family_type"]) == hh]
            picked = rng.sample(pool, 9)
            for r in picked:
                r["_fin"] = round(AGE_KNOW[g] + EDU_DELTA.get(r["education_level"], 0.0) + rng.gauss(0, NOISE_SD), 1)
            picked.sort(key=lambda r: -r["_fin"])
            for i, level in enumerate(("상", "중", "하")):
                for j, r in enumerate(picked[i * 3:(i + 1) * 3]):
                    n += 1
                    pid = f"{g}-{n:02d}"
                    m = re.match(r"^(\S+?)\s?씨", r["persona"])
                    people.append({
                        "person_id": pid, "age_group": g, "age": r["age"], "path": "guide_only", "band": "", "score": "",
                        "diligence": round(min(0.95, max(0.05, DILIGENCE[g] + rng.uniform(-0.15, 0.15))), 3),
                        "knowledge": level, "disposition": rng.choice(["optimistic", "cautious"]),
                        "seed": int(hashlib.sha256(r["uuid"].encode()).hexdigest()[:12], 16),
                        "backstory": r["persona"], "backstory_banned_hits": "", "fin_score": r["_fin"],
                        "name": m.group(1) if m else "", "sex": r["sex"], "education": r["education_level"],
                        "occupation": r["occupation"], "family_type": r["family_type"], "household": hh,
                        "marital_status": r["marital_status"], "region": r["district"], "uuid": r["uuid"]})
                    shows[pid] = {k: r[k] for k in ("persona", "professional_persona", "family_persona", "cultural_background")}
    out = ROOT / "data" / "personas_nemotron81.csv"
    with out.open("w", encoding="utf-8-sig", newline="") as f:
        w = csv.DictWriter(f, fieldnames=FIELDS + ["household"])
        w.writeheader()
        w.writerows(people)
    (ROOT / "data" / "raw" / "nemotron" / "profiles_81.json").write_text(json.dumps(shows, ensure_ascii=False, indent=1),
                                                                        encoding="utf-8")
    print(len(people), "명 →", out.relative_to(ROOT))
    for g in AGES:
        for hh in ("1인 가구", "그 외 가족 동거", "자녀 있는 가구"):
            ps = [p for p in people if p["age_group"] == g and p["household"] == hh]
            print(g, hh, "| 금융지식 상중하 평균", [round(sum(p["fin_score"] for p in ps if p["knowledge"] == L) / 3, 1) for L in "상중하"],
                  "| 학력", dict(collections.Counter(edu_group(p["education"]) for p in ps)))


def main():
    if "--81" in sys.argv:
        return main81()
    rows = pq.read_table(SRC, columns=COLS).to_pylist()
    rng = random.Random(SEED)
    people, shows = [], {}
    for g, (lo, hi) in AGES.items():
        pool = [r for r in rows if lo <= r["age"] <= hi]
        picked = rng.sample(pool, 3 * PER_LEVEL)
        for r in picked:
            r["_fin"] = round(AGE_KNOW[g] + EDU_DELTA.get(r["education_level"], 0.0) + rng.gauss(0, NOISE_SD), 1)
        picked.sort(key=lambda r: -r["_fin"])
        n = 0
        for i, level in enumerate(("상", "중", "하")):
            grp = picked[i * PER_LEVEL:(i + 1) * PER_LEVEL]
            disp = ["optimistic", "cautious"] * (PER_LEVEL // 2)
            rng.shuffle(disp)
            for r, d in zip(grp, disp):
                n += 1
                pid = f"{g}-{n:02d}"
                m = re.match(r"^(\S+?)\s?씨", r["persona"])
                people.append({
                    "person_id": pid, "age_group": g, "age": r["age"], "path": "guide_only", "band": "", "score": "",
                    "diligence": round(min(0.95, max(0.05, DILIGENCE[g] + rng.uniform(-0.15, 0.15))), 3),
                    "knowledge": level, "disposition": d,
                    "seed": int(hashlib.sha256(r["uuid"].encode()).hexdigest()[:12], 16),
                    "backstory": r["persona"], "backstory_banned_hits": "", "fin_score": r["_fin"],
                    "name": m.group(1) if m else "", "sex": r["sex"], "education": r["education_level"],
                    "occupation": r["occupation"], "family_type": r["family_type"], "marital_status": r["marital_status"],
                    "region": r["district"], "uuid": r["uuid"]})
                shows[pid] = {k: r[k] for k in ("persona", "professional_persona", "family_persona", "cultural_background")}
    with OUT.open("w", encoding="utf-8-sig", newline="") as f:
        w = csv.DictWriter(f, fieldnames=FIELDS)
        w.writeheader()
        w.writerows(people)
    SHOW.write_text(json.dumps(shows, ensure_ascii=False, indent=1), encoding="utf-8")
    print(len(people), "명 →", OUT.relative_to(ROOT))
    for g in AGES:
        for L in "상중하":
            ps = [p for p in people if p["age_group"] == g and p["knowledge"] == L]
            eg = {}
            for p in ps:
                eg[edu_group(p["education"])] = eg.get(edu_group(p["education"]), 0) + 1
            print(g, L, "금융지식", round(sum(p["fin_score"] for p in ps) / len(ps), 1), "| 학력", eg,
                  "| 무직", sum(p["occupation"] == "무직" for p in ps))


if __name__ == "__main__":
    sys.exit(main())
