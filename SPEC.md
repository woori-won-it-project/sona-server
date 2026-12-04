# SPEC.md

> Sona 서버가 **무엇을 만드는지**와 **지금까지 정한 것**을 적는 문서다. 작업 규칙은 `AGENTS.md`에 있다.
> 기준: `dev` a36fcbf (2026-11-28). 문서와 코드가 다르면 코드가 기준이고, 문서를 고친다.

## 1. 개요

Sona는 보험사 담당자가 **약관·상품설명서를 올리면, 소비자가 오해할 만한 부분을 미리 찾아 주는 B2B 서비스**다.

1. 금감원 분쟁조정 자료(사례·해결기준·결정례)에서 비슷한 분쟁을 찾아 **점검 질문**을 만든다.
2. 담당자가 질문과 기준 답(예/아니오)을 고르고 승인한다.
3. 서로 다른 **페르소나**(가상 소비자)가 상품설명서를 읽고 질문에 답한다.
4. 오답률로 오해 위험을 보여 주고, 설명서 **수정 제안**을 만든다.
5. 설명서를 고쳐 다시 올리면 **같은 조건으로 재실험**해 전후를 비교한다.

## 2. 기술 스택

| 영역 | 선택 | 버전 |
|---|---|---|
| 언어·프레임워크 | Java, Spring Boot (Gradle wrapper) | 21, 3.5.16, 9.9.2 |
| DB | PostgreSQL + pgvector + pg_trgm | 16 (pgvector 0.8.7) |
| 메시징·캐시 | RabbitMQ, Redis | 3.13.7, 7.4.12 |
| 임베딩 | OpenAI `text-embedding-3-small` | 1536차원 |
| LLM (페르소나·생성) | OpenAI GPT `gpt-6-luna`, 기본값 `mock` | 설정 `sona.llm.*` (`LLM_PROVIDER=openai`, 키는 `OPENAI_API_KEY`). 호출은 `global/llm/OpenAiLlmClient` 한 곳 |
| 데이터 수집·가공 | Python (`scripts/`) | 3.11 |
| 코드 정렬 | Spotless + palantir-java-format | 2.103.0 |
| 운영 | AWS (ECR, RDS, Parameter Store `/sona/prd/`) | `infra/prod/` |

## 3. 구조

### 폴더

| 경로 | 내용 |
|---|---|
| `api-spring/` | Spring 서버 |
| `scripts/collector/` | 금감원 자료 수집·청킹·임베딩·검색 평가 (Python) |
| `api-spring/src/main/resources/db/migration` | **스키마의 유일한 기준** (Flyway, 앱 시작 때 자동 적용). `ddl-auto`는 `validate` |
| `infra/docker-compose.yml` | 로컬 인프라 (postgres, rabbitmq, redis) |
| `infra/prod/` | 운영 compose |

### 패키지 (`com.sona.api`)

기능별 패키지 아래에 `api`(컨트롤러·요청/응답) / `application`(서비스) / `domain`(엔티티·리포지토리)을 둔다.

| 패키지 | 역할 |
|---|---|
| `global` | 공통 응답·에러, 인증, 설정, LLM 클라이언트 |
| `member` | 사번 로그인 |
| `review` | 검수(한 번의 점검 작업)와 진행 단계 |
| `document` | 약관·설명서 파일, 조항 |
| `question` | 점검 질문, 3지선다 보기, 근거 |
| `persona` | 페르소나와 읽기 엔진 |
| `experiment` | 실험 실행·응답·채점 |
| `revision` | 수정 제안 |

### 프로필

| 프로필 | 용도 |
|---|---|
| `local` (기본) | 로컬 Docker DB·RabbitMQ·Redis |
| `mock` | H2 메모리 DB + 가짜 데이터. 외부 연결 없이 화면 개발용. **지식 테이블 없음** |
| `prod` | 운영. 비밀값은 Parameter Store |
| `test` | 테스트 (`application-test.yml`) |

### 테이블

| 묶음 | 테이블 | 소유 |
|---|---|---|
| 지식 데이터 | `dispute_case`, `case_chunk`, `case_tag` | 데이터 담당. **서비스는 읽기만** → 8장 |
| 서비스 | `members`, `reviews`, `documents`, `clauses`, `questions`, `question_options`, `question_evidences`, `personas`, `review_personas`, `experiments`, `experiment_documents`, `experiment_responses`, `reading_memos`, `revision_suggestions` | 서비스 |

검수(`reviews`)를 지우면 딸린 데이터가 모두 지워진다 (`ON DELETE CASCADE`).

## 4. 용어

| 용어 | 뜻 |
|---|---|
| 검수 (review) | 상품 하나를 점검하는 한 번의 작업 |
| 약관 / 상품설명서 | `TERMS` / `PRODUCT_GUIDE` (특약 `SPECIAL_TERMS`) |
| 조항 (clause) | 약관 안의 한 덩어리 (예: 제11조) |
| 분쟁 자료 | 금감원 사례(`CASE`) / 해결기준(`STANDARD`) / 결정례(`DECISION`) |
| 청크 (chunk) | 검색용으로 자른 분쟁 자료 조각 |
| 질문 출처 | `CASE_BASED`(분쟁사례 기반) / `MISUNDERSTANDING`(AI 예상 오해) / `MANUAL`(담당자 작성) |
| 기준 답 | 질문의 정답 `YES` / `NO` |
| 페르소나 | 가상 소비자. 고정 패널 81명 = 나이대 3 x 가구 형태 3 x 금융 지식 3, 칸당 3명 (7장) |
| 패널 | NVIDIA Nemotron-Personas-Korea(CC BY 4.0)에서 뽑은 합성 인물. `db/migration/V2__personas_panel.sql` |
| 정보 경로 | `GUIDE`(설명서를 직접 읽음) / `AGENT_TALK`(설계사 설명을 들음). **페르소나는 약관을 보지 않는다** |
| 읽기 메모 | 페르소나가 읽고 남긴 메모. 답할 때는 설명서 없이 메모만 본다 |
| 오해율 | (오답 + 판단 불가) / 전체 × 100. 페르소나 응답은 '모르겠다'가 없어 판단 불가가 생기지 않는다 (7장) |
| critical 오해 | 실제보다 더 받는다고 믿는 오해 |
| 실험 | `INITIAL`(첫 실험) / `RERUN`(수정 후 재실험) |

## 5. 검수 흐름 (`reviews.current_step`)

```
DOC_UPLOAD → ANALYZING → QUESTION_SELECT → ANSWER_APPROVE → PERSONA_SELECT
  → EXPERIMENT → REPORT → REVISION → REUPLOAD → (EXPERIMENT 재실험)
```

- `ANALYZING`, `EXPERIMENT`는 처리 중 표시와 중복 실행 방지에 쓴다.
- 첫 실험 이후에는 질문·기준 답·페르소나를 바꿀 수 없고, 상품설명서만 다시 올릴 수 있다.

## 6. API 공통 규칙

| 항목 | 규칙 |
|---|---|
| 경로 | `/api/v1/...` (헬스체크만 `/api/health`) |
| 성공 응답 | `{"data": ...}` (`ApiResponse`) |
| 에러 응답 | `{"code", "message", "details"}` (`ErrorResponse`). 프론트는 `code`로 분기, `message`는 그대로 표시 가능 |
| 에러 코드 | `global/error/ErrorCode.java`가 목록의 기준 |
| 인증 | 사번 로그인 (`/api/v1/auth/login`). JWT + Redis는 진행 중 |
| API 명세 | Swagger (`/swagger-ui/index.html`) + 팀 api.md |

## 7. 페르소나 실험

설명서를 사람처럼 **읽고 → 일부만 기억(메모)하고 → 설명서 없이 메모만 보고 답한다.**
원칙: 잘못된 믿음을 넣지 않는다 (시나리오 금지). 차이는 **정보를 덜어 내는 방식**으로만 만든다 (덜 보고, 덜 이해하고, 덜 기억함).
근거와 실험 기록: `feat/29-persona-pilot` 브랜치의 `persona-pilot/EVIDENCE.md` (8-29 ~ 8-47). ✅ = 설문 근거, ⚠️ = 목표 정답률(상 70~80 · 중 50~60 · 하 40 이상)에 맞춘 가정값.

### 7.1 패널 (누가 읽나)

| 항목 | 정한 것 |
|---|---|
| 구성 | 나이대(20·40·60대) x 가구 형태(1인 / 그 외 가족 동거 / 자녀 있는 가구) x 금융 지식(상·중·하) = 27칸, 칸당 3명 = **81명 고정** |
| 인물 | NVIDIA Nemotron-Personas-Korea 에서 나이·가구 칸마다 9명 무작위 → 학력·직업·성별은 실제 분포 그대로. 한 줄 소개만 AI 소개 글에 쓴다 |
| 금융 지식 | 개인 점수 = 나이대 금융지식 점수 + 학력 보정 + 개인차 → 칸 안 순위로 상·중·하 3명씩. 나이대·학력 값 ✅ 2024 전국민 금융이해력 조사 (20대 73.3 · 40대 76.6 · 60대 71.1 / 고졸 미만 -6.7 · 고졸 -1.2 · 대졸 이상 +2.3), 개인차(표준편차 12) ⚠️ |
| 꼼꼼함 | 나이대 평균 ± 0.15. 평균 ✅ 보험연구원 2019 '가입 전 정보를 찾아봤다' (20대 0.47 · 40대 0.60 · 60대 0.46) |
| 나이 배수 | ✅ 보험연구원 2019 '가입한 보험의 보장내용을 알고 있다' 40대 기준 → 20대 0.71 · 40대 1.0 · 60대 0.56 (`AgeGroup.memoryFactor`). 메모 한도와 내용을 볼 확률에 곱한다 |
| 가구 형태·성별 | 점수 계산에 쓰지 않는다 (결과를 나눠 보는 분류용) |
| 정보 경로 | 모두 `GUIDE` (설명서만 읽음). 성향(낙관/신중)은 남아 있지만 효과가 거의 없다 (1~2%p) |

### 7.2 읽기 (`PersonaReader`, `ReadingRules`)

| 장치 | 정한 것 |
|---|---|
| 문장 건너뛰기 | 읽힐 확률 = (0.70 + 0.25 x 꼼꼼함 + 단계 보정 상 0.2 · 중 0.1) x 위치(앞 30% 1.0 → 끝 0.7) x 형식(제목·⚠️ 경고 1.3 · 괄호·주석 0.5) x 문장 종류 ⚠️ |
| 내용 통째로 놓치기 | 질문마다 핵심 문구를 볼 확률 = (0.2 + 꼼꼼함 + 단계 보너스 상 0.5 · 중 0.3 · 하 0.15 + 개인 점수 보정) x 나이 배수 x 형식 가중치, 최대 1 ⚠️. 나이 배수는 1로 **자르기 전에** 곱한다. 못 보면 그 문구가 든 문장을 모두 가린다 (같은 내용이 여러 번 나와도 한 번에) |
| 긴 문장 자르기 | 하만 100자 넘으면 '…' ⚠️ |
| 어려운 용어 가리기 | 하 40% · 중 10% → '□□' ⚠️ |

### 7.3 메모

| 항목 | 정한 것 |
|---|---|
| 한도 | 설명서 길이 x 단계 비율(상 50% · 중 25% · 하 5%) x 꼼꼼함 계수(0.6~1.4) x 나이 배수 ⚠️. 넘으면 코드가 자른다 |
| 구간 나누기 | 상 4구간 · 중 3구간 · 하 1구간으로 본 글을 나눠 구간마다 적는다 (한 번에 적으면 뒷부분이 아무에게도 안 남았다) |
| 메모 습관 | 상: 숫자·조건·예외 빠짐없이 / 중: 개념 위주 + 숫자 2~3개 / 하: 개념 몇 가지, 숫자 거의 없음 (`PersonaCard`) |
| 경고문 기억 | 메모할 글에 '⚠' 가 있을 때만 중·하에 한 줄 붙인다 (중: 숫자는 한두 개만 / 하: 경고가 있었다는 정도) |

### 7.4 답하기·채점

| 항목 | 정한 것 |
|---|---|
| 답하기 | 메모만 보고 3지선다 (정답 1 + 오해 2)를 고른다. **'모르겠다'는 없다** (오해의 방향을 보려고) |
| 답하는 습관 | 상: 메모와 보기를 하나씩 대조 / 하: 메모에 없으면 감으로 |
| 채점 | 코드로 한다. LLM을 쓰지 않는다 (`Grader`). 더 받는다고 믿는 오답 = critical 오해 |
| 보기 | 첫 실험 때 한 번 만들고 재실험에도 그대로 쓴다. 정답 위치는 질문 id로 고정 |
| 재현성 | 같은 조건이면 같은 결과가 나오도록 시드를 고정한다 (`SeededRandom`) |
| 찍기 기준선 | 안 읽고 고르면 AI 도 약 45% 를 맞힌다. 점수 해석 때 바닥으로 본다 |

### 7.5 재실험 (수정 전후 비교)

| 항목 | 정한 것 |
|---|---|
| 같게 두는 것 | 패널·문항·보기·기준 답. **설명서만 바뀐다** |
| 메모 한도 | 첫 실험 설명서 길이로 계산한다 (`RunPlan.memoDocChars`). 고친 설명서가 길어져도 기억 용량이 늘지 않게 |

### 7.6 설명서 수정 규칙 (09 수정 제안 기준)

1. 숫자·기간·비율·금액·조건·대상·예외는 바꾸거나 더하거나 빼지 않는다. 표현만 고친다.
2. 많이 틀린 한도·예외는 구간 맨 앞에 '⚠️ 꼭 확인하세요:' 로 먼저 알린다.
3. 괄호나 ※ 주석 속 예외는 본문 문장으로 꺼낸다.
4. 한 문장은 60자 안팎으로 짧게.
5. 어려운 용어 뒤에 쉬운 풀이를 괄호 없이 붙인다 (괄호 속 문장은 덜 읽힌다, 7.2).
6. 문항과 연결된 핵심 문구는 글자 그대로 둔다.
7. 표의 숫자는 그대로 둔다.
8. 경고 줄 하나에는 한 가지 사실만.
9. 경고 줄은 문서 전체에서 중·하가 가장 많이 틀린 3곳에만.

- 검증 (파일럿): 숫자가 사라지거나 새로 생기면, 핵심 문구가 빠지면 수정안을 거절하고 다시 만든다.
- 파일럿 결과 (WON 암보험 6문항, 81명, 수정 전후 각 2번): 정답률 58 → 75%, critical 오해 142 → 76건. 상 80 · 중 52 · 하 42 → 87 · 74 · 63.

### 7.7 수정 제안 만들기 (09, `RevisionSuggestionService`, 이슈 #56)

| 항목 | 정한 것 |
|---|---|
| 단위 | 실험 x 문항에 제안 하나. 리포트의 정답 근거 문장 하나를 고친다. 다시 만들면 같은 행을 바꾼다 |
| 원본 | 바꾸지 않는다. 담당자가 제안을 보고 직접 고친 PDF 를 10 에서 올리고 11 에서 재실험한다 |
| AI 에 주는 것 | 근거 문장과 앞뒤 문장, 정답, 금융지식별 정답률, 고른 보기, 틀린 원인(못 봄 / 기억 못 함 / 기억했는데 틀림), 읽은 사람 수, 핵심 문구 (`prompts/revision_suggest_v1.md`) |
| 규칙 9 적용 | 고칠 문항(정답률 80% 미만) 중 중·하 평균 정답률이 가장 낮은 3문항만 경고 줄 허용 |
| 코드 검사 (`RevisionChecker`) | 원문 숫자가 다 남았나, 새 숫자가 없나, 원문에 있던 핵심 문구가 남았나, 경고 줄이 허용된 문항에 한 줄뿐인가. 걸리면 문제를 알려 주고 다시 만든다 (최대 3번, 넘으면 `REVISION_GENERATION_FAILED`) |
| 근거 문장이 없을 때 | 핵심 문구가 설명서에 없으면 만들지 않는다 (`REVISION_SOURCE_UNAVAILABLE`) |
| 저장 | `revision_suggestions` 의 원문·수정문·이유·쪽 + 수정 종류 `change_type`(경고 먼저 / 괄호 꺼내기 / 문장 나누기 / 용어 풀이 / 표현 다듬기)·바꾼 점 `change_notes` |
| API | `GET /api/v1/experiments/{id}/revisions` (문항 목록·제안 상태), `GET`·`POST /api/v1/experiments/{id}/questions/{questionId}/revision` (조회·만들기). 바꾸기 전/후 표시는 프론트가 계산 |
| mock | `MockRevisionAi`: 숫자를 건드리지 않고 괄호 꺼내기·문장 나누기만 한다. 화면 확인용 |

## 8. 분쟁 자료 검색 (RAG)

약관 조항 하나를 넣으면 비슷한 금감원 분쟁사례를 찾는다. **질문 만들기와 근거 보여주기**에 쓴다. 페르소나는 이 데이터를 쓰지 않는다 (설명서만 본다). 데이터 담당: 승태.

### 8.1 테이블 (지식 테이블)

| 테이블 | 내용 | 주로 쓰는 컬럼 |
|---|---|---|
| `dispute_case` | 분쟁 자료 1건 | `doc_kind`(CASE/STANDARD/DECISION), `category`(검색은 항상 `보험`), `title`, `source_url`, `complaint`(**소비자가 믿은 것**), `dispute_issue`(쟁점), `decision_reason`(**실제 판단**), `consumer_warning` |
| `case_chunk` | 검색용 조각 + 임베딩 | `dispute_case_id`, `chunk_type`, `content`(앞에 `[안건명]`), `embedding`(vector 1536) |
| `case_tag` | 자료 태그 | `axis='CONCEPT'` = 개념 태그 (검색 보정용) |

- 서비스는 **읽기만** 한다. JPA Entity를 만들지 않고 `JdbcTemplate`·native query로 읽는다.
- 데이터는 dump로 받는다 (앱을 한 번 실행해 Flyway 로 테이블을 만든 뒤 `bash scripts/db-restore.sh dumps/<파일>`). `mock` 프로필에는 이 테이블이 없으므로 가짜 검색 결과를 돌려준다.

### 8.2 검색 순서 (확정)

1. 조항 원문을 `text-embedding-3-small`(1536)로 임베딩한다. 모델이 다르면 결과가 의미 없다.
2. 후보를 종류별로 따로 뽑는다: 사례·해결기준 조각 상위 50개, 결정례 조각 상위 50개 (`DECISION_CLAUSE` 제외 — 약관 원문이라 아무 조항과도 비슷하게 나온다).
3. 자료 단위 점수 = `0.7 × (1 - 가장 가까운 거리) + 0.3 × 가장 높은 word_similarity`
4. 개념 태그 보정: 조항 개념과 자료 개념이 겹치면 +0.10 (자료 10% 넘게 붙은 흔한 개념 제외). 개념 목록 파일은 데이터 담당이 `resources/`로 넘길 예정이며, 그 전에는 1~3, 5번만으로 구현해도 된다.
5. 최종: **사례·해결기준 상위 14 + 결정례 상위 6 = 20건**

```sql
-- 2번 후보 (사례·해결기준). 결정례는 doc_kind = 'DECISION' AND chunk_type <> 'DECISION_CLAUSE'
SELECT c.id, c.dispute_case_id, d.doc_kind, d.title,
       c.embedding <=> CAST(:vec AS vector) AS distance,
       word_similarity(:clauseText, c.content) AS keyword
FROM case_chunk c
JOIN dispute_case d ON d.id = c.dispute_case_id
WHERE d.category = '보험'
  AND d.doc_kind IN ('CASE', 'STANDARD')
  AND c.embedding IS NOT NULL
ORDER BY c.embedding <=> CAST(:vec AS vector)
LIMIT 50;
```

- 검증: 평가 조항 33개 정답표(v5, 1,024쌍) 기준 recall@20 0.942 (capped 0.947), 정답을 못 찾는 조항 0개. Spring 구현 후 파이썬 결과와 순위가 같은지 확인한다.
- 순위·점수는 화면에 보여주지 않는다. LLM에 넘길 근거를 고르는 용도다.

### 8.3 질문 만들기에 쓸 때 (`CASE_BASED`)

흐름: 조항 → 8.2 검색 20건 → LLM이 예·아니오 질문 + 기준 답(YES/NO) + 이유 생성 → 저장. **아직 구현 전이다.**

| 항목 | 정한 것 |
|---|---|
| 관련 없는 자료 | 20건 중 약 80%는 관련 없다. 프롬프트에 **"조항과 관련 없는 사례는 무시하라"** 지시를 반드시 넣는다 |
| LLM에 넘길 칸 | `complaint`(소비자가 믿은 것)와 `decision_reason`(실제 판단)이 질문의 핵심 재료다 |
| 오해 보기 | `complaint`를 같이 주면 지어낸 오해가 아니라 **실제로 분쟁 난 오해**가 된다 |
| 질문 저장 | `questions.source_type = CASE_BASED`, `reference_answer` YES/NO |
| 보기 저장 | `question_options`: 정답 1 + 오해 2, 위험한 오해는 `is_critical` |
| 근거 저장 | `question_evidences`: `clause_id`, `case_chunk_id`(ID만) + **`evidence_text`(글 복사본) 필수**. 데이터를 다시 자르면 조각 ID가 바뀌고 FK는 `ON DELETE SET NULL`이라, 근거 글은 복사본으로 남긴다 |
| LLM | OpenAI GPT (임베딩과 같은 `OPENAI_API_KEY`). mock에서도 돌아가야 한다 |
| 프롬프트 | 버전을 붙인 파일로 관리한다 (AGENTS.md) |

## 9. 확정된 결정

> 무언가를 새로 정한 PR은 이 표에 한 줄을 추가한다. 바뀐 결정은 지우지 않고 "→ 날짜 변경"을 적는다.

| 날짜 | 정한 것 | 이유 |
|---|---|---|
| 2026-11-23 | 저장소 2개 (server, front). FastAPI 없이 Spring 하나 | 배포·관리 대상을 줄이고, LLM은 HTTP 호출이라 Spring으로 충분 |
| 2026-11-23 | 스키마는 `infra/init.sql`이 기준, `ddl-auto: validate` → 2026-11-30 변경 | 어느 PC에서나 같은 구조. JPA가 몰래 스키마를 바꾸지 않게 |
| 2026-11-23 | 사번 로그인 (소셜 로그인 없음) | B2B 내부 사용자 |
| 2026-11-25 | 분쟁 검색: 종류별 후보 분리 7+3, 벡터 0.7/키워드 0.3, 개념 태그 보정 | 결정례가 후보를 독차지하는 문제 해결, recall@10 0.706 → 0.836 |
| 2026-11-28 | 검색 결과 개수 K=10 → 20 (14+6) | recall 0.80 → 0.94, 못 찾는 조항 1 → 0. K=30은 +0.005뿐. 대신 precision 0.31 → 0.20이라 질문 생성에서 무관 사례 무시 지시 필요 |
| 2026-11-25 | 지식 테이블 3개 (`crawl_job`, `gold_*` 삭제) | 서비스가 쓰지 않는 테이블 정리. 정답지는 파일로 관리 |
| 2026-11-25 | 커밋·PR 제목 `TYPE: 요약` (대문자), dev 머지는 Squash | 기록 통일, PR 하나 = 기능 하나 |
| 2026-11-25 | 코드 정렬 Spotless + palantir. 로컬 자동 정렬, CI는 검사만 | 사람마다 다른 코드 모양 방지 |
| 2026-11-25 | 비밀값 유출 방지는 GitHub Push protection | push 단계에서 막아 공개 저장소에 키가 남지 않게 |
| 2026-11-27 | 운영: RDS(PostgreSQL), ECR, Parameter Store | 관리형 DB·이미지 저장소, 비밀값 분리 |
| 2026-11-28 | 페르소나 LLM도 OpenAI GPT로 통일 (11-27 Claude 안 철회) | 임베딩과 같은 키·결제 하나로 관리 |
| 2026-11-27 | 이슈 브랜치 자동 생성 Action 제거, 수동 생성 유지 | 이름 규칙이 사람 입력에 달려 있어 자동화 이득이 적음 |
| 2026-11-27 | 페르소나는 설명서만 읽고, 메모 → 3지선다, 코드 채점 | 예/아니오는 AI 가 상식으로 95~100% 맞힘, 서술형은 채점 AI 가 흔들림. 3지선다 + 코드 채점으로 같은 사람 점수 흔들림 7.1 → 3.5 |
| 2026-11-30 | 페르소나 고정 패널 81명 (나이 x 가구 형태 x 금융 지식, NVIDIA 합성 인물), 나이 배수, 메모 습관, 재실험 메모 한도 고정, 설명서 수정 규칙 9개 (7장) | 팀 승인. 파일럿에서 수정 전후 모든 연령의 중·하 정답률이 반복 오차보다 크게 오름 (EVIDENCE.md 8-47) |
| 2026-11-30 | 페르소나 LLM 모델 `gpt-6-luna` (이슈 #44) | 승인된 81명 실험(#30)을 이 모델로 냈다. 다른 모델로 바꾸면 정답률이 달라질 수 있어 재실험이 필요 |
| 2026-11-30 | 스키마는 Flyway `db/migration`이 기준 (`V{yyyyMMddHHmm}__설명.sql`, 머지된 파일 수정 금지), 앱 시작 때 자동 적용. 공용 DB는 V2로 baseline. 지식 테이블 데이터는 dump로만 공유 (이슈 #46) | `init.sql`은 볼륨을 처음 만들 때만 실행돼 스키마가 바뀔 때마다 모두 DB를 다시 만들어야 했고, 공용 RDS에는 손으로 적용해야 했음 |
| 2026-12-01 | 09 수정 제안은 문항마다 근거 문장 하나를 고쳐 보여 주기만 한다. 원본 수정·등록은 담당자가 10 에서. 규칙 5 용어 풀이는 괄호 없이 필수 (이슈 #56) | 기존 흐름(제안 → 직접 수정 → 재업로드 → 재실험) 유지. 리포트 근거 문장과 같은 기준이라 "왜 틀렸나"와 "어떻게 고치나"가 이어진다. 괄호 속 문장은 읽힐 확률이 0.5배 |
| 2026-12-01 | 운영 배포는 health 실패 시 직전 이미지로 자동 롤백, CD는 실패로 표시. 성공 시 서버의 `sona-api` 이미지는 현재 + 직전 2개만 남김 (이슈 #61) | 실패한 배포가 서버를 내려 둔 채로 남지 않게, 실패 사실은 CD 결과로 드러나게. 태그 붙은 옛 이미지가 배포마다 디스크에 쌓이지 않게 |
| 2026-12-01 | Flyway `out-of-order: true` (이슈 #60) | 타임스탬프 버전이라 먼저 만든 파일이 늦게 머지되면 "적용된 것보다 낮은 버전"이 되어 공용 서버에서 앱이 시작되지 않음 |
| 2026-12-01 | 모니터링: actuator 는 8080 에 health·prometheus 만 노출, 외부는 CloudFront 에서 /actuator/health 만 통과. 운영 로그는 JSON(ECS), 요청마다 X-Request-Id. 메트릭 태그에 ID 값 금지 (이슈 #72) | 관리 포트를 나누면 ALB 헬스체크·deploy.sh 가 깨짐. Grafana Cloud(Prometheus·Loki) 수집 준비. ID 태그는 시계열 폭증 |
| 2026-12-01 | 운영 수집기 Grafana Alloy(v1.22.0, 호스트 네트워크): 앱 메트릭 localhost:8080/actuator/prometheus·서버 메트릭·sona-prd 컨테이너 로그를 Grafana Cloud 로. 라벨은 env·app·container·service·level 만. 접속 정보는 Parameter Store monitoring.*, 없어도 앱 배포는 계속. 모든 컨테이너 로그 10MB×3 (이슈 #74) | 서버 네트워크 수치를 정확히 보려면 호스트 네트워크 필요. 모니터링 장애가 배포를 막지 않게. 로그로 디스크가 차지 않게 |
| 2026-12-01 | 응답시간 p95 는 고정 SLO 버킷(http 25ms~30s 10개, LLM 1s~300s 9개, 실험 10s~2h 10개)으로 근사. Micrometer 기본 히스토그램은 켜지 않음 (이슈 #76) | 기본 히스토그램은 예상 시계열이 Grafana Cloud 무료 한도의 42~94%, 고정 버킷은 14~22% |
| 2026-12-02 | 페르소나가 읽을 상품설명서 글(clauses)은 실험 시작 때 PDF 에서 만든다. 첫 버전은 승인 문항의 상품설명서 근거 쪽 + 가까운 쪽을 15,000자까지(`sona.experiment.guide-chars`), 수정본은 이전 버전과 같은 쪽. PDFBox 쪽별, 위치 정렬 끔. 10 수정본 등록 `POST /reviews/{id}/documents` (documentType=PRODUCT_GUIDE, files 1개, 첫 실험 완료 후, 버전 +1, REUPLOAD) (이슈 #90) | 문항은 설명서 전체로 만들어 근거가 어디든 있을 수 있고, 전체를 읽히면 메모가 앞에서 차서 뒷부분 근거를 아무도 기억 못 함(파일럿 8-21). V1·V2 같은 쪽이어야 전후 비교가 공정. 정렬하면 표 칸이 섞임 |
| 2026-12-02 | 실험 실행은 RabbitMQ quorum 큐 `sona.experiment.run`(prefetch 1, 동시 2, `sona.experiment.queue-concurrency`). 실험 시작 커밋 후 넣고, 처리 끝나야 ack. 다시 온 메시지는 반쯤 저장된 응답·메모를 지우고 처음부터, 끝난 실험은 건너뜀. 전달 3번 초과 → 실패 큐 `sona.experiment.run.dead` → FAILED. 큐에 못 넣으면 FAILED. RabbitMQ 없는 mock·test 는 `sona.experiment.queue=thread`(앱 스레드 풀, 시작 때 실행 중 실험 FAILED 정리) (이슈 #93) | 배포·재시작 때 돌던 실험이 끊기지 않게. RabbitMQ 인프라는 이미 로컬·운영에 있음. 결과를 지우고 다시 돌아 응답 중복 없음. 같은 메시지가 앱을 계속 죽이지 않게 전달 한도 |
| 2026-12-03 | 13 전후 비교 `GET /reviews/{id}/experiments/compare?baselineExperimentId&targetExperimentId`. 같은 검수의 완료된 두 실험, baseline 회차 < target 회차. 응답 분포(정답·일반 오답·치명적 오답·판단 불가, 비율 %)와 문항별 수정 전 → 수정 후 오답률. 문항 원문·수정문은 수정 전 실험의 09 수정 제안, 없으면 상품설명서 근거 문장. 오답률 20% 이하로 내려가면 오해 해소 (이슈 #109) | 프론트 13 화면 계약에 맞춤. 치명적 오답은 실제보다 더 받는다고 믿는 보기 |
| 2026-12-03 | 검수 목록 `GET /reviews` 의 `filename` 은 처음 등록한 상품설명서(V1) 파일명, `latestVersion` 은 가장 최근 상품설명서 버전(없으면 null) (이슈 #116) | 수정본으로 다른 파일을 올려도 검수 이름이 바뀌지 않고, 같은 상품을 여러 번 검수해도 번호·버전으로 구분 |
| 2026-12-03 | 문서 등록 칸 확인: 파일명에 "약관"만 있으면 상품설명서 칸·10 수정본에 올릴 수 없고, "설명서"·"요약서"만 있으면 약관 칸에 올릴 수 없다. 400 `DOCUMENT_SLOT_MISMATCH`. 두 말이 다 있거나 둘 다 없으면 막지 않는다. 파일명은 NFC 로 합쳐서 본다 | 통합 테스트에서 약관이 상품설명서 칸에 들어가 검수 이름·실험이 꼬임. 내용으로 판별하기 전 가장 싼 가드레일 (이슈 #118) |
| 2026-12-03 | 약관·상품설명서 상품 확인: 02 등록·10 수정본(기존 약관과 비교)에서 앞 2쪽의 상품명(표지에서 가장 큰 "…보험" 제목, 없으면 "무배당·(무) … 보험" 패턴)을 코드로 뽑아, 괄호·무배당·문서 종류 말·숫자·공백을 지운 이름이 같거나 한쪽이 다른 쪽을 포함하면 같은 상품. 다르면 400 `DOCUMENT_PRODUCT_MISMATCH`(상품명 포함), 못 뽑으면 통과 + WARN. `sona.document.product-check.mode` off/warn/block(기본 block) | 파일명 칸 확인(#119)은 다른 상품끼리 섞여도 통과. AI 호출 없이 싸게 막고, 판정 로그로 잘못 막은 사례를 찾는다 (이슈 #126) |
| 2026-12-03 | section 방식 읽을 범위: 장 제목은 번호 순서 + 장 이름 말(특이사항·자격요건·지급사유·산출기초·배당·해약환급금·보험가격지수·보장범위지수), 지급사유 장 하위 제목은 제목 말(구성·지급사유·지급제한·보장내용)이 있을 때만. 특약·주계약 머리줄은 `-` `■` `□` `▶` 등 기호 + 무배당. 지급사유 장을 못 찾으면 쪽 순서대로 13,000자까지. 최종 고르기는 남은 문항이 8개 미만이면 특약당 제한 없이 모두 (이슈 #124) | 동양생명 문서 6종 중 3종이 0자·10만 자·3천 자로 깨짐. 공용 서버에서도 `selectedChars=0` 반복. 실속플러스는 6문항 중 3문항만 남음 |
| 2026-12-03 | section 방식은 숫자형 문항만 쓴다(`sona.question.section.numeric-only`, 기본 true): 숫자 후보 없는 구간은 만들지 않고 조건형·대상형은 코드 검사에서 뺀다(NOT_NUMERIC). 오답 다시 쓰기(`sona.question.section.rewrite.enabled`) 기본 true (이슈 #131) | 검수 39(급여실손) 7문항이 모두 문장 보기 조건형이라 정답만 길고 구체적이어서 평균 98.8(상 100·중 100·하 96.3)로 변별력이 없었음. 팀 규칙(파일럿·06 화면)은 숫자형 3지선다 |
| 2026-12-03 | API 응답 시각(LocalDateTime)은 서버 시간대 오프셋을 붙여 보낸다(운영 UTC → `Z`, 형식 `yyyy-MM-dd'T'HH:mm:ssXXX`). 화면은 한국 시간으로 표시한다 (이슈 #136, front #113) | 시간대 없이 UTC 를 보내 화면이 9시간 이르게 보였음 |
| 2026-12-03 | 페르소나 동시 수는 `sona.experiment.persona-concurrency`(기본 4, 운영 Parameter Store). 실험별로 돌아가며 실행해 작은 실험이 큰 실험 뒤에 밀리지 않게 한다 (이슈 #136) | 한 줄 대기열이라 81명 실험이 돌면 다른 실험이 끝날 때까지 기다렸음 |
| 2026-12-03 | 페르소나 GPT 호출(읽기·답하기)은 429·5xx·시간 초과만 최대 3번 재시도(지수 백오프+지터, Retry-After 존중, 최대 60초). 400 등은 바로 실패. 메트릭 `sona.llm.retries`, `sona.llm.rate.limited` (이슈 #136) | 81명 x 2번 호출 중 하나만 429 로 실패해도 실험 전체가 실패했음 |
| 2026-12-03 | 문서 등록 칸 확인을 강화: 약관 칸은 파일 이름에 "약관", 상품설명서 칸·10 수정본은 "설명서" 또는 "요약서"가 있어야 올릴 수 있다. 없으면 400 `DOCUMENT_SLOT_MISMATCH`. 프론트도 파일을 고를 때 같은 규칙으로 막는다 (이전 규칙: 한쪽 말만 있을 때만 판단) (이슈 #146) | 강의 자료 같은 보험 문서가 아닌 PDF도 "첨부 완료"로 올라가 분석까지 진행됨 |
| 2026-12-04 | 분쟁사례 근거의 출처 날짜는 dispute_case.registered_at(게시일)을 쓴다. meta.decision_date(결정일)는 null인 문서가 있어 쓰지 않는다. (이슈 #153) | 로컬 DB 보험 445건 모두 registered_at 이 있지만 meta.decision_date 는 결정일을 못 찾은 문서(예: 64378)에서 null |
| 2026-12-04 | 직접 작성 질문에서 "각각"이 있거나 묻는 대상을 와/과/랑/및으로 둘 이상 늘어놓은 숫자 질문은 MULTIPLE_NUMERIC_ANSWERS로 막는다. 두 대상의 차이·합계를 묻는 질문은 통과한다. (이슈 #155) | "암 진단비랑 수술비는 각각 얼마인가요?"처럼 정답이 둘인 질문이 검사를 통과해 3지선다 보기와 실험 결과가 틀어짐 |
| 2026-12-04 | 검수 상세(GET /reviews/{id})에 activeExperiment(끝나지 않은, 즉 COMPLETED·FAILED가 아닌 가장 최근 실험: experimentId·experimentType·parentExperimentId·roundNumber·status·documentId·documentVersion)와 activeManualQuestionJob(PENDING·QUEUED·RUNNING인 직접 작성 작업: jobId·status·questionId·questionText)을 담는다. 없으면 null. 화면은 이 값으로 진행 화면을 복원한다. (이슈 #160) | 실험 중인 검수는 진행 중 실험 ID를 얻을 API가 없어 이어하기가 불가했고, 직접 작성 작업은 같은 탭에서만 복원됨 |

## 10. 아직 정하지 않은 것

- 질문 생성(`CASE_BASED`, `MISUNDERSTANDING`)과 Spring 검색(8.2) 구현 담당
- 질문 생성 때 LLM에 넘길 입력 형식 (20건 전체 / 사례별 어떤 칸)
- 조항 개념 뽑기 방식과 개념 목록 파일 위치 (`resources/`)
- 만든 질문이 좋은지 확인하는 기준
- 분쟁사례의 "소비자가 믿은 것 / 실제 판단"을 질문 재료로 정리하는 방식
- 공용 개발 DB 운영 방식

## 11. 참고 문서

| 문서 | 위치 | 비고 |
|---|---|---|
| 기능 명세 (코드 주석의 `spec x.x`) | 팀 노션 | 이 SPEC.md와 다른 문서. 장 번호는 그 문서 기준 |
| API 명세 (코드 주석의 `api.md`) | 팀 노션 v0.4 | Swagger와 함께 확인 |
| ERD | sona-v2 최종본 | `db/migration`이 기준 |
| 실행 방법 | `README.md` | |
