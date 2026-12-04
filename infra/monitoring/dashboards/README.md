# Grafana 대시보드

Grafana Cloud 에서 쓰는 SONA 대시보드 JSON 입니다. 메트릭·로그 수집 설정은 루트 `README.md` 의 모니터링 절을 봅니다.

| 파일 | 대시보드 | 언제 보나 |
|---|---|---|
| `sona-overview.json` | 통합 모니터링 | 첫 화면. 상태를 한눈에 보고 아래 5개로 이동 (손으로 관리, 생성기 대상 아님) |
| `sona-ai.json` | AI | GPT 비용·호출 수·실패·지연, 분석 단계별 소요시간 |
| `sona-service.json` | 서비스 | API 요청 수·오류(4xx/5xx)·응답시간, RabbitMQ 작업 큐 |
| `sona-system.json` | 시스템 | 서버 CPU·메모리·디스크, JVM 힙·작업 스레드·DB 커넥션 |
| `sona-business.json` | 업무 | 검수 진행·단계별 건수, 문서 분석·실험·수정 제안 성공/실패 건수 |
| `sona-logs.json` | 로그 | ERROR/WARN 로그 검색, requestId 로 요청 하나 추적 |

## Grafana 에서 가져오기

1. Grafana → **Dashboards → New → Import**
2. **Upload dashboard JSON file** 로 이 폴더의 JSON 을 올립니다.
3. 데이터소스 선택 칸에서 Prometheus(`DS_PROMETHEUS`)와 Loki(`DS_LOKI`)를 고릅니다.
   JSON 에는 실제 데이터소스 uid 가 없고 `${DS_PROMETHEUS}`, `${DS_LOKI}` 변수만 들어 있습니다.
4. **Import**. 같은 uid(`sona-ai` 등)로 다시 가져오면 기존 대시보드를 덮어씁니다.

`sona-overview.json` 의 링크는 `/d/sona-ai` 처럼 uid 로 걸려 있어서 5개를 먼저 가져와야 열립니다.

## JSON 다시 만들기 (`gen_dashboards.py`)

`sona-ai`·`sona-service`·`sona-system`·`sona-business`·`sona-logs` 5개는 `gen_dashboards.py` 가 만듭니다.
패널을 고칠 때는 JSON 을 직접 고치지 말고 스크립트를 고친 뒤 다시 만듭니다. 표준 라이브러리만 씁니다 (Python 3.10+).

```bash
cd infra/monitoring/dashboards
python gen_dashboards.py            # 이 폴더의 JSON 5개를 덮어씀
git diff --stat .                   # 바뀐 대시보드 확인
```

- `--out DIR`: 다른 폴더에 씁니다 (비교용).
- `--deploy DIR --prom-uid UID --loki-uid UID`: 데이터소스 uid 를 넣고 `__inputs` 를 뺀 사본을 DIR 에 씁니다 (Grafana API 로 바로 올릴 때).
  실제 uid 가 들어가므로 DIR 은 저장소 밖에 두고 커밋하지 않습니다.

Grafana 화면에서 고친 내용은 스크립트에 옮겨 적어야 다음 생성 때 사라지지 않습니다.

## 커밋 전에

- JSON 에 토큰·비밀번호·API 키, Grafana 스택 URL·계정 이름, 인스턴스 ID, 실제 데이터소스 uid 가 없는지 봅니다.
  화면에서 **Export → Export for sharing externally** 를 켜야 uid 가 `${DS_...}` 변수로 바뀝니다.
