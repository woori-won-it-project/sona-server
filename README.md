# Sona Server

보험 약관·설명서 문구를 금감원 분쟁조정 사례와 대조해 소비자 오해 소지를 검증하는 B2B 서비스 **Sona**의 백엔드 모노레포입니다.

## 폴더 구조

```
server/
├── api-spring/        # Spring Boot API (+ Dockerfile)
│   └── src/main/resources/db/
│       ├── migration/ # DB 스키마 (Flyway, 앱 시작 때 자동 적용. 스키마의 단일 소유자)
│       └── seed/      # 테스트 계정 (local·prod 프로필에서만 적용)
├── scripts/
│   ├── db-dump.ps1 / db-dump.sh        # 로컬 DB 지식 테이블 → dumps/sona_knowledge_YYYY-MM-DD.dump
│   ├── db-restore.ps1 / db-restore.sh  # 지식 dump → 로컬 DB (지식 테이블 3개만 교체)
│   └── collector/     # 금감원 데이터 수집·청크·임베딩 (Python, 일회성)
├── infra/
│   └── docker-compose.yml
├── dumps/             # dump 파일 위치 (커밋 금지)
├── data/raw/          # 원본 파일 위치 (커밋 금지)
└── .env.example
```

## 기술 스택

| 영역 | 스택 | 버전 |
|---|---|---|
| API | Java (Gradle toolchain) | 21 |
| | Spring Boot | 3.5.16 |
| | Gradle (wrapper) | 9.9.2 |
| | springdoc-openapi-starter-webmvc-ui | 2.10.1 |
| | Spring Data JPA, Validation, Actuator, AMQP, Data Redis, Lombok | Spring Boot BOM 관리 |
| 임베딩 | OpenAI `text-embedding-3-small` (1536차원) | Spring 설정 `sona.embedding.*` |
| 스크립트 | Python (`scripts/` 수집·임베딩) | 3.11 |
| DB | PostgreSQL + pgvector | `pgvector/pgvector:pg16` (pgvector 0.8.7) |
| 메시징 | RabbitMQ | `rabbitmq:3.13.7-management` |
| 캐시 | Redis | `redis:7.4.12` |
| 앱 이미지 | Spring 빌드 / 실행 | `eclipse-temurin:21-jdk` / `eclipse-temurin:21-jre` |
| 인프라 | Docker Compose | |

버전을 바꿀 때는 이 표와 함께 `api-spring/build.gradle`, `api-spring/gradle/wrapper/gradle-wrapper.properties`, `api-spring/Dockerfile`, `infra/docker-compose.yml`을 같이 수정합니다.

## 사전 설치

- **공통(필수)**: [Docker Desktop](https://www.docker.com/products/docker-desktop/)
- **백엔드 개발자 추가**: Java 21, IntelliJ IDEA
- **수집·임베딩 스크립트 실행 시에만**: Python 3.11

## 처음 한 번: `.env` 만들기

```powershell
# Windows PowerShell
Copy-Item .env.example .env
```

```bash
# Mac
cp .env.example .env
```

`.env`를 열어 `POSTGRES_PASSWORD`, `RABBITMQ_PASSWORD`에 **로컬용 아무 값**이나 채웁니다. `SONA_AUTH_JWT_KEY`, `SONA_AUTH_CSRF_KEY`에는 `openssl rand -base64 32`로 만든 서로 다른 값을 하나씩 넣습니다. 이 네 값 중 하나라도 비어 있으면 compose가 실행되지 않습니다(인프라만 띄울 때도 같습니다). 임베딩(OpenAI)을 쓸 때만 `OPENAI_API_KEY`를 채우면 됩니다.

> `.env`는 절대 커밋하지 않습니다. `.gitignore`에 등록되어 있습니다.

## 실행 방법

모든 명령은 **레포 루트(`server/`)** 에서 실행합니다.

### A. 백엔드 개발자: 인프라는 Docker, 앱은 IDE에서 실행

1) 인프라(postgres, rabbitmq, redis) 띄우기

```bash
docker compose -f infra/docker-compose.yml --env-file .env up -d
```

2) Spring API: IntelliJ에서 `api-spring` 폴더를 Gradle 프로젝트로 열고 `ApiApplication`을 실행합니다. 터미널에서 실행하려면 다음과 같이 합니다.

```powershell
# Windows PowerShell
cd api-spring; .\gradlew.bat bootRun
```

```bash
# Mac
cd api-spring && ./gradlew bootRun
```

루트 `.env`를 자동으로 읽기 때문에 IntelliJ에 환경변수를 따로 넣지 않아도 됩니다. 기본 프로필은 `local`입니다.

앱이 시작될 때 Flyway 가 `db/migration` 의 스키마와 페르소나 81명, `db/seed` 의 테스트 계정을 DB 에 자동으로 넣습니다. 이미 적용된 파일은 다시 실행하지 않습니다. 테스트 계정 비밀번호는 담당자에게 받습니다(저장소에는 해시만 있습니다).

### B. 프론트 개발자: 백엔드 전체를 컨테이너로

```bash
docker compose -f infra/docker-compose.yml --env-file .env --profile app up -d --build
```

끝입니다. 종료할 때는 `--profile app down`을 실행합니다(데이터는 유지됩니다).

### 접속 주소

| 대상 | 주소 |
|---|---|
| Spring health | http://localhost:8080/api/health |
| Swagger UI | http://localhost:8080/swagger-ui/index.html |
| RabbitMQ 관리 화면 | http://localhost:15672 (`.env`의 RABBITMQ_USER / PASSWORD) |
| PostgreSQL | localhost:5432 (`.env` 값) |

### 현재 로그인 회원 정보 조회

`GET /api/v1/auth/me`는 기존 HttpOnly Access 쿠키로 식별한 회원의 이름과 사번을 반환합니다.
요청에 회원 ID, 본문 또는 CSRF 헤더가 필요하지 않습니다.

성공 응답은 `200 OK`이며 `Cache-Control: no-store` 헤더를 포함합니다.

```json
{
  "data": {
    "member": {
      "name": "홍길동",
      "employeeNumber": "EMP001"
    }
  }
}
```

Access 쿠키가 없거나 만료되었거나 세션 또는 회원이 유효하지 않으면 `401 UNAUTHORIZED`를 반환합니다.
인증 쿠키 발급·재발급·로그아웃은 기존 인증 API를 사용합니다.

### 직접 작성 검증 문항 비동기 API

`POST /api/v1/reviews/{reviewId}/questions`와 `PATCH /api/v1/questions/{questionId}`에
`Prefer: respond-async`를 보내면 기존 `{ "questionText": "..." }`를 접수한 뒤
`202 Accepted`, `Location`, `data.jobId`를 반환합니다. 헤더를 보내지 않는 클라이언트에는 기존 동기 응답을 제공합니다.

`GET /api/v1/questions/jobs/{jobId}`는 작업 소유자에게 `data.status`를 반환합니다.
`PENDING`, `QUEUED`, `RUNNING`이면 조회를 계속합니다. `SUCCEEDED`이면
`data.questionId`로 `GET /api/v1/questions/{questionId}`에서 결과를 조회할 수 있습니다.
`FAILED`이면 `data.failure`에 `code`, `message`, `details`가 포함됩니다.
같은 검수에 동일한 작업이 진행 중이면 기존 작업 ID를 반환하고, 다른 생성·수정 작업은 `REVIEW_PROCESSING`으로 거절합니다.

local·prod에서는 전용 RabbitMQ 큐 `sona.question.manual.run`을 사용하고,
mock·test에서는 프로세스 내 워커가 같은 DB 작업을 실행합니다.

## 테스트 실행 (`./gradlew build`)

통합 테스트는 테스트 전용 DB `sona_test`(사용자·비밀번호도 `sona_test`)에 연결합니다. 위 compose 의 개발용 DB(`sona`)에는 이 계정이 없어서, 그대로 `./gradlew build` 를 돌리면 `password authentication failed for user "sona_test"` 로 테스트 대부분이 실패합니다. 공용 DB 에는 연결하지 않습니다.

CI 와 같은 설정의 테스트 DB 를 빈 포트(예: 55432)에 잠깐 띄우고, 접속 정보를 환경변수로 넘겨 실행합니다.

```bash
# 테스트 DB 띄우기 (값은 테스트 전용, 실제 비밀번호 아님)
docker run -d --rm --name sona-test-db -p 55432:5432 \
  -e POSTGRES_DB=sona_test -e POSTGRES_USER=sona_test -e POSTGRES_PASSWORD=sona_test \
  pgvector/pgvector:pg16
```

```powershell
# Windows PowerShell
$env:TEST_DB_URL="jdbc:postgresql://localhost:55432/sona_test"; $env:TEST_DB_USER="sona_test"; $env:TEST_DB_PASSWORD="sona_test"
cd api-spring; .\gradlew.bat build
```

```bash
# Mac
cd api-spring && TEST_DB_URL=jdbc:postgresql://localhost:55432/sona_test TEST_DB_USER=sona_test TEST_DB_PASSWORD=sona_test ./gradlew build
```

끝나면 `docker rm -f sona-test-db` 로 지웁니다(`--rm` 이라 데이터는 남지 않습니다). 환경변수를 주지 않으면 `localhost:5432/sona_test` 로 연결합니다(`src/test/resources/application-test.yml`).

## 데이터 받기 (지식 dump 복원)

분쟁조정 지식 테이블(`dispute_case`, `case_chunk`, `case_tag`)의 데이터만 dump 로 주고받습니다. 테이블 구조는 Flyway 가 만들기 때문에 dump 에는 데이터만 들어 있습니다. 파일 이름은 `sona_knowledge_YYYY-MM-DD.dump`(만든 날짜) 형식입니다.

1. 인프라를 띄우고 **앱을 한 번 실행합니다**(위 "실행 방법"). Flyway 가 테이블을 만듭니다. 테이블이 없으면 복원 스크립트가 멈추고 알려 줍니다.
2. 팀 드라이브에서 최신 dump(예: `sona_knowledge_2026-11-30.dump`)를 받아 `dumps/`에 넣습니다.
3. 복원 스크립트를 실행합니다. 인자가 없으면 `dumps/`에서 **가장 최근에 수정된** `.dump` 파일을 복원하고, 시작 전에 어떤 파일인지 출력합니다. 특정 파일을 복원하려면 경로를 인자로 줍니다.

```powershell
# Windows PowerShell
.\scripts\db-restore.ps1                                        # dumps/ 의 최신 .dump
.\scripts\db-restore.ps1 dumps\sona_knowledge_2026-11-30.dump   # 파일 지정
```

```bash
# Mac
bash scripts/db-restore.sh                                        # dumps/ 의 최신 .dump
bash scripts/db-restore.sh dumps/sona_knowledge_2026-11-30.dump   # 파일 지정
```

복원은 한 트랜잭션에서 지식 테이블 3개를 비우고(`DELETE`) dump 를 넣습니다. 중간에 실패하면 아무것도 바뀌지 않습니다. 다른 테이블(검수·질문 등)은 건드리지 않으며, 질문 근거(`question_evidences`)는 글 복사본이 남고 `case_chunk_id` 만 비워집니다.

> 받은 파일의 수정 시각이 다운로드 시각으로 바뀌므로, `dumps/`에 dump가 여러 개 있으면 파일을 지정하는 편이 안전합니다.

로컬에 PostgreSQL 클라이언트가 없어도 됩니다. 스크립트가 `docker` 명령으로 컨테이너 안의 도구를 사용합니다.

dump 만들기(데이터 담당자 전용): `db-dump.ps1` / `db-dump.sh`. 지식 테이블 3개와 그 id 시퀀스의 데이터만 담습니다. 인자가 없으면 `dumps/sona_knowledge_YYYY-MM-DD.dump`(오늘 날짜)로 저장하고, 경로를 인자로 주면 그 경로로 저장합니다(같은 이름이 있으면 덮어씁니다).

```powershell
.\scripts\db-dump.ps1                     # dumps/sona_knowledge_<오늘>.dump
.\scripts\db-dump.ps1 dumps\test.dump     # 경로 지정
```

> PowerShell에서 스크립트 실행이 막히면 `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned`를 한 번 실행하세요.

## 스키마 바꾸기 (Flyway)

스키마는 `api-spring/src/main/resources/db/migration` 의 SQL 파일이 기준입니다. 앱이 시작될 때 아직 적용되지 않은 파일만 순서대로 적용하고, 적용 이력은 DB 의 `flyway_schema_history` 테이블에 남습니다. `git pull` 후 앱을 실행하기만 하면 되고, DB 를 다시 만들 필요가 없습니다.

- 새 파일 이름: `V{yyyyMMddHHmm}__설명.sql` (예: `V202612011430__add_reviews_memo.sql`). 시각을 버전으로 써서 여러 명이 동시에 만들어도 겹치지 않게 합니다.
- 머지 순서가 버전 순서와 달라도 됩니다. 이미 적용된 것보다 낮은 버전 파일은 다음 시작 때 이어서 적용됩니다 (`out-of-order`).
- **머지된 파일은 수정하지 않습니다.** 고칠 것이 있으면 새 파일을 추가합니다. (이미 적용된 파일이 바뀌면 앱이 시작되지 않습니다)
- 서비스 테이블을 바꾸면 mock 프로필용 `mock/schema.sql` 도 같이 바꿉니다.
- `V1__init.sql`, `V2__personas_panel.sql` 은 Flyway 도입 전 구조와 페르소나 81명입니다. 공용 DB(개발·운영)는 이미 이 상태라 버전 2 로 baseline 만 찍히고 그 뒤 파일부터 적용됩니다.

Flyway 도입 전(`infra/init.sql`)에 만든 로컬 DB 는 한 번 다시 만듭니다.

```bash
git pull
docker compose -f infra/docker-compose.yml --env-file .env down -v   # -v: DB 데이터 삭제
docker compose -f infra/docker-compose.yml --env-file .env up -d
# 앱을 한 번 실행해 Flyway 로 테이블을 만든 뒤, 최신 지식 dump 를 dumps/에 넣고 restore 스크립트 실행
```

## 운영(prod) 설정

운영 서버(AWS)는 `prod` 프로필로 실행합니다. 로컬 개발에는 영향이 없습니다.

| 파일 | 용도 |
|---|---|
| `api-spring/src/main/resources/application-prod.yml` | 운영 설정. DB 접속 정보와 비밀값은 AWS Parameter Store(`/sona/prd/`)에서 읽어 옵니다 |
| `infra/prod/docker-compose.yml` | 운영 서버용 compose. postgres 없음(RDS 사용), ECR 이미지 사용, 8080만 노출 |

Parameter Store 키 (값은 AWS에만 저장, 커밋 금지):

| 키 | 유형 |
|---|---|
| `/sona/prd/spring.datasource.url` | String |
| `/sona/prd/spring.datasource.username` | String |
| `/sona/prd/spring.datasource.password` | SecureString |
| `/sona/prd/spring.rabbitmq.password` | SecureString |
| `/sona/prd/sona.embedding.api-key` | SecureString |
| `/sona/prd/sona.llm.provider` | String (`openai`. 없으면 `mock` = 가짜 응답) |
| `/sona/prd/sona.llm.model` | String (없으면 `gpt-6-luna`) |
| `/sona/prd/sona.llm.api-key` | SecureString (OpenAI 키) |
| `/sona/prd/sona.question.analysis.model` | String (문서 분석·질문 생성 모델. 없으면 `sona.question.validation.model`, 둘 다 없으면 분석 요청이 `AI_CALL_FAILED`) |
| `/sona/prd/OPENAI_API_KEY` | SecureString (문서 분석·직접 작성 문항 보기 생성용 OpenAI 키. 없으면 두 기능만 꺼지고 앱은 정상 시작) |
| `/sona/prd/sona.cors.allowed-origins` | String (콤마로 여러 개. 배포 프론트 `https://dxzuxt288lrcx.cloudfront.net` + 배포 프론트 도메인 `https://www.woorisona.site` + 공용 서버에 붙는 로컬 프론트 `http://localhost:5173`. 없으면 브라우저 요청이 `Invalid CORS request` 403) |

### 모니터링 구성

운영 compose 의 `alloy`(Grafana Alloy, 설정 `infra/prod/alloy/config.alloy`)가 수집해 Grafana Cloud 로 보냅니다. 모든 데이터에 `env="prd"`, `app="sona"` 라벨이 붙습니다.

- 메트릭 (Prometheus, 30초마다): 앱 `localhost:8080/actuator/prometheus`(`job="sona-api"`, `sona_*` 커스텀 메트릭 포함) + 서버 CPU·메모리·디스크·네트워크(`job="integrations/unix"`)
- 로그 (Loki): 이 compose 프로젝트 컨테이너의 도커 로그. 라벨은 `container`·`service`, 앱(JSON 로그)은 `level` 도. requestId·memberId 는 라벨이 아니라 본문에 있습니다
- 접속 정보는 `deploy.sh` 가 Parameter Store 에서 읽어 환경변수로 넘깁니다. 없어도 앱 배포는 계속됩니다 (alloy 만 전송 실패)

| 키 (`/sona/prd/` 아래) | 유형 |
|---|---|
| `monitoring.prometheus-url` | String (`.../api/prom/push` 까지) |
| `monitoring.prometheus-user` | String (숫자) |
| `monitoring.loki-url` | String (`https://logs-prod-...grafana.net`, 경로 없이) |
| `monitoring.loki-user` | String (숫자) |
| `monitoring.token` | SecureString (Grafana Cloud 토큰, 두 곳 공용) |

- 외부에는 `/actuator/health` 만 열려 있습니다 (CloudFront). `/actuator/prometheus` 는 서버 안에서만 읽습니다
- 모든 서비스의 도커 로그는 컨테이너당 10MB × 3개까지만 남깁니다
- 확인: 서버에서 `docker compose -f infra/prod/docker-compose.yml logs --tail 50 alloy`

대시보드 (`infra/monitoring/dashboards/*.json`: 통합·서비스·업무·AI·시스템·로그):

- `sona-overview.json`(통합 모니터링)은 앱 상태·서버 리소스·검수·실험 현황·오늘 AI 예상 비용·알림·ERROR 로그를 한 화면에 모은 첫 화면입니다. 상단 링크로 나머지 5개 대시보드로 이동합니다 (5개를 먼저 가져와야 링크가 열림)

1. Grafana Cloud → Dashboards → New → Import 에서 JSON 파일을 올립니다.
2. 데이터 소스 선택 칸에서 Prometheus 는 `grafanacloud-...-prom`, Loki 는 `grafanacloud-...-logs` 를 고릅니다 (JSON 에는 uid 가 없고 가져올 때 고르게 되어 있음).
3. 같은 uid(`sona-service` 등)로 다시 가져오면 덮어씁니다. 대시보드를 화면에서 고쳤다면 JSON 으로 내보내 이 폴더에 반영합니다.

## 주의사항

- `.env`, 원본 데이터(`data/raw/`, hwp 등), dump 파일은 **절대 커밋하지 않습니다.** 이 레포는 public입니다.
- `spring.jpa.hibernate.ddl-auto`는 `validate`로 둡니다. `create`/`update`로 바꾸지 마세요. 스키마 변경은 `db/migration` 에 새 파일을 추가하는 방식으로만 합니다.
