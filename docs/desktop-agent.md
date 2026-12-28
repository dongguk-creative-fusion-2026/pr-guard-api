# 데스크톱 AI에서 PR Guard 사용하기

Windows 사용자는 홈페이지에서 **Codex에 연결**을 눌러 MSI를 열고 설치한다. 새 Codex 대화에 팀 샌드박스 PR URL만 붙이면 Skill이 기존 리뷰를 조회한다. 새 분석은 “이 PR을 분석해줘”라고 요청한다. 공개 샌드박스 모드에서 이 저장소의 열린 PR 분석과 보고서 열람에는 로그인이 필요 없다. 다른 프로젝트는 기존 멤버십과 GitHub 로그인을 사용한다.

## 일반 코드 PR의 AWS 비용 비교

대상 프로젝트의 실행 검증을 켜고 대표 시나리오를 `.prguard/aws-cost-scenario/run.sh`에 커밋한다. 기존 `.prguard/sqs-scenario`도 지원한다. 스크립트는 저장소 루트에서 실행된다. 기준과 변경 커밋에서 같은 입력을 사용하도록 테스트 드라이버와 입력 파일을 시나리오 폴더에 둔다. 두 폴더의 Git tree가 달라지면 비교를 중단한다.

| 서비스 | 로컬에서 관측하는 값 | 월 견적 범위 |
|---|---|---|
| SQS Standard | 단건 SendMessage 건수와 메시지 크기 | CloudCostTree의 구간별 전송 정가 |
| S3 Standard | 단일 PutObject, GetObject, HeadObject 건수와 업로드 바이트 | PUT 및 GET/HEAD 요청료. 선택적으로 신규 객체 보관료 |
| Lambda | 동기 및 비동기 Invoke 건수와 비동기 페이로드 크기 | 요청료. 선택적으로 x86 온디맨드 실행 시간 요금 |

AWS SDK에 `AWS_ENDPOINT_URL_SQS`, `AWS_ENDPOINT_URL_S3`, `AWS_ENDPOINT_URL_LAMBDA`를 전달한다. S3는 path-style 주소를 사용한다. 객체 한 개의 테스트 상한은 32MiB, 객체 저장소는 64MiB다. 같은 시나리오 폴더에 아래와 같은 `fixtures.json`을 두면 기존 객체와 Lambda 반환값을 재현한다. 기본 Lambda 동기 응답은 빈 JSON 객체다. 핸들러는 실행되지 않는다.

```json
{"s3Objects":{"orders/template":"example"},"lambdaResponses":{"notify":{"ok":true}}}
```

```shell
prguard cost --repo . --base main --head HEAD --region ap-northeast-2 --monthly-runs 1000000
prguard result 123 --region ap-northeast-2 --monthly-runs 1000000 --offline-prices
```

S3와 Lambda는 AWS Price List의 해당 리전 요금표를 사용한다. `awsCost.services`는 서비스별 관측량과 단가 출처, 과금 항목별 수량과 금액을 제공한다. 합계는 산정 가능한 범위의 정가 차액이다. 무료 구간·계약 할인·전송료·KMS·재시도 등은 운영 계정 청구 내역에서 별도로 확인한다. 미지원 작업이나 실패한 시나리오는 비용 절감으로 처리하지 않는다.

- `--s3-retention-days 30`은 매번 고유한 새 객체를 생성한다는 가정으로 정상 상태의 저장료를 추가한다. 월 30일 기준이며 시나리오 안에서 같은 키를 덮어쓴 경우 마지막 크기를 사용한다. 이미 있던 fixture 객체는 신규 저장량에서 제외한다.
- `--lambda-memory-mb 512 --lambda-base-billed-ms 100 --lambda-head-billed-ms 120`은 각 버전의 호출당 청구 시간 가정으로 실행료를 추가한다. 모든 호출이 해당 설정을 대표할 때 사용한다. 제공하지 않으면 요청료만 계산한다.
- `--offline-prices`는 번들 가격표를 사용한다. S3/Lambda 스냅샷은 `python cli/refresh_aws_prices.py`로 갱신한다. SQS는 CloudCostTree v0.2.50을 사용하며 Windows에서 SQS 가격을 계산하려면 Docker Desktop의 Linux 컨테이너가 필요하다.

실제 SDK로 확인하려면 boto3가 설치된 환경에서 `python cli/tests/sqs_cost_demo.py --aws --region ap-northeast-2 --offline-prices`를 실행한다. 전체 PR 경로는 JDK 21·Docker Desktop·Python requests·Go 1.26 이상에서 아래 명령으로 검증한다.

```shell
./gradlew test bootJar
docker build -t prguard-aws-runner:verify runner
python cli/tests/sqs_pr_flow.py --image prguard-aws-runner:verify
```

## 홈페이지 설치 경로를 로컬에서 검증하기

1. API 서버에 `prguard.agent.public-sandbox=true`와 운영 API 토큰을 설정한다. 등록된 `dongguk-creative-fusion-2026/pr-guard-sandbox` 프로젝트의 댓글, 원격 실행을 끈다. 공개 모드는 기본으로 꺼져 있다.
2. Windows x64, Python 3.12에서 `python cli/build_windows_setup.py --output build/desktop --api-origin http://localhost:8080`을 실행한다. 빌더는 공식 Python 런타임의 고정 SHA-256을 확인하고 CLI·런타임·Skill을 사용자 단위 MSI에 포함한다.
3. 웹 빌드 후 생성한 `PRGuard-Codex-Setup.msi`를 웹의 `.next/`에 복사한다. 웹 서버에 이 파일의 SHA-256을 `PRGUARD_INSTALLER_SHA256`으로 설정하고 `API_BASE_URL`을 해당 API에 맞춘다. 홈은 설치 버튼을 표시한다. 다운로드 라우트는 매번 파일 해시를 대조한다. 기존 운영 화면은 `/dashboard`에서 운영자 인증 후 접근한다.
4. 기존 CLI와 Skill이 없는 테스트 사용자로 홈페이지에서 설치한다. CLI는 `%LOCALAPPDATA%\PRGuard\Desktop`, Skill은 `%CODEX_HOME%\skills\prguard`(기본 `%USERPROFILE%\.codex\skills\prguard`)에 설치된다.
5. 브라우저부터 설치까지 자동 검증하려면 Python Playwright, Chrome이 있는 Windows에서 `python cli/tests/homepage_install.py --homepage http://localhost:3000 --package build/desktop/PRGuard-Codex-Setup.msi --artifacts build/connect-e2e`를 실행한다. 실제 홈페이지 링크를 클릭해 내려받은 MSI를 설치하고 CLI와 API 상태를 검사한다.
6. **새 프로젝트 없는 Codex 대화**에 PR 링크와 함께 분석을 명시적으로 요청한다. 대화 기록의 Skill 읽기와 CLI 호출, 응답의 SHA·리뷰 ID, 서버의 `Agent analyze` / `Agent result` 로그를 비교한다. 다음 새 대화에서 같은 URL을 보내면 신규 리뷰가 생기지 않아야 한다.

## 로컬 서버 설정

API와 웹을 각각 해당 저장소의 README에 따라 실행한다. 두 서버에 같은 `API_TOKEN`을 설정하고 API의 `WEB_URL`과 웹의 `AGENT_WEB_URL`을 브라우저가 접근할 수 있는 동일한 origin으로 설정한다. 로컬 예시는 `http://localhost:3000`이다. 웹의 `API_BASE_URL`은 Spring 서버 주소다. CLI는 `PRGUARD_API_URL`을 우선 사용하고, MSI에 내장된 서버 주소가 없으면 `http://localhost:8080`을 사용한다. ZIP을 설치할 때는 에이전트 실행 환경에 서버 주소를 설정한다. 운영 서버 주소에는 HTTPS를 사용한다.

GitHub OAuth 앱에 콜백 `<AGENT_WEB_URL>/agent/oauth/callback`을 등록하고 웹 서버에 `AGENT_GITHUB_CLIENT_ID`, `AGENT_GITHUB_CLIENT_SECRET`을 설정한다. 로그인은 공개 계정 ID만 확인한다. PR 조회와 분석에는 기존 백엔드의 GitHub 설정을 사용한다.

웹에서 GitHub 로그인을 활성화하면 일반 사용자는 연결 페이지와 자신이 승인받은 보고서에 접근할 수 있다. 기존 대시보드와 서버 액션은 운영자 전용이다. 웹에 `AGENT_DASHBOARD_PASSWORD`를 설정한 뒤 사용자명 `admin`으로 접속해 저장소를 등록할 수 있다. 데스크톱에서 분석만 시연하려면 프로젝트 설정에서 GitHub 댓글 게시와 원격 테스트 실행을 꺼둔다. 기존 프로젝트의 분석 정책은 모든 진입점에서 동일하게 적용된다.

운영자가 GitHub의 숫자 사용자 ID를 확인한 뒤 멤버십을 추가한다. 아래는 psql 변수에 실제 값을 대입하는 예다. ID는 로그인 이름 변경의 영향을 받지 않는다.

```sql
INSERT INTO agent_project_members (github_user_id, project_id)
VALUES (:github_user_id, :project_id) ON CONFLICT DO NOTHING;

DELETE FROM agent_project_members
WHERE github_user_id = :github_user_id AND project_id = :project_id;
```

## Skill 준비

API 저장소 루트에서 Windows x64용 로컬 번들을 만든다.

```shell
python cli/build_skill.py --target windows/amd64 --output build/desktop
```

ZIP 내부의 `prguard/`를 AI 앱이 읽는 Skill 디렉터리에 추가한다. Codex의 기본 위치는 `~/.codex/skills/prguard/`다. AI가 셸을 실행할 수 있어야 한다. 사용자가 PR 링크를 주면 Skill이 설치 스크립트를 실행한다. Windows 번들은 공식 Python 임베디드 런타임을 포함하므로 사용자 PC에 별도의 Python 설치가 필요 없다. 세션은 Windows 자격 증명 관리자에 보관한다.

`--target windows/arm64` 또는 `--target posix`로 해당 플랫폼용 번들을 생성할 수 있다. POSIX 설치에는 Python 3, venv, pip 네트워크 접근과 시스템 키체인이 필요하다. 설치 스크립트가 전용 환경과 CLI를 준비한다. 릴리스 전에는 ZIP 자체를 사용하면 된다. `--download-url <고정 HTTPS 주소>`를 주면 CLI ZIP과 작은 Skill ZIP을 분리해 생성한다. 설치 시 Skill에 기록한 SHA-256으로 내려받은 CLI를 검증한다. 빌드 명령은 파일을 업로드하지 않는다.

## 요청과 결과

- `prguard doctor --json`은 Git, 연결 및 세션 상태를 확인한다. `projects`는 접근 가능한 저장소, `pulls --repo owner/name`은 마지막 동기화 기준 열린 PR을 보여준다.
- `prguard review <PR URL> --json`은 새 분석 없이 최신 리뷰와 현재 SHA를 보여준다. PR 번호만 입력할 때 Git 원격이 하나면 자동 선택하며, 여러 개라면 `--repo owner/name`으로 지정한다.
- `prguard invariant status <PR URL> --json`은 최근 결과를 읽는다. 로그인한 멤버는 `invariant suggest`로 변경 코드·테스트 일부를 OpenAI에 보내 후보를 제안받을 수 있다. `invariant run <PR URL> --head <SHA> --rule post-author-preserved-on-update`는 샌드박스 전용이다. Actions 활성화와 권한이 필요하다. 후보는 자동 실행되지 않는다.
- 각 명령의 `--help`로 사용법을 확인한다. 기존 CLI와의 호환을 위해 JSON 응답은 기존 형식으로 유지한다. 종료 코드는 성공 0, 입력 2, 인증 3, 서버·통신 4, 미지원 5다. 진단 결과는 각 항목의 상태를 확인한다.

- `prguard analyze <PR URL> --json`은 GitHub에서 현재 head를 확인한다. 폴링·웹훅과 같은 큐를 사용하고 프로젝트, PR 번호, SHA가 같은 기본 리뷰 ID를 반환한다. 웹의 명시적인 재분석은 별도 run이다.
- `prguard auth login --json`은 첫 호출에서 브라우저를 열고 사용자 코드를 반환한다. 같은 명령을 다시 실행하면 승인 상태를 확인한다. 디바이스 코드는 10분, 사용자 세션은 7일간 유효하다. 브라우저 자동 실행이 어려우면 `--no-browser`를 사용한다.
- `prguard result <ID> --wait 20 --json`은 판정, 요약, 근거, SHA와 권한 검사를 거치는 보고서 URL을 반환한다. 대기 중인 작업은 같은 ID로 다시 조회한다.
- `prguard auth logout --json`으로 CLI 연결을 해제한다. 접근 권한은 분석 생성과 결과 조회 시점마다 검사한다.

Windows에서 설치 스크립트가 반환하는 명령은 `prguard.ps1`이다. PowerShell에서는 호출 연산자 `&`로 경로와 인수를 따로 전달한다.

## 통합 검증

Java 21로 API의 `gradlew test bootJar`, 웹의 `npm ci`, `npm test`, `npm run build`를 실행한다. 빌드한 Skill ZIP을 풀고 포함된 설치 스크립트로 CLI를 설치한다. 아래 테스트에는 Docker, Python requests, Node, 설치한 CLI가 필요하다.

```shell
python cli/tests/desktop_flow.py --jar build/libs/app.jar --web ../pr-guard-web --cli "<설치 스크립트가 반환한 경로>"
```

테스트는 임시 PostgreSQL과 로컬 GitHub 응답을 사용한다. 실제 CLI, OS 자격 증명 저장소, 웹 로그인 콜백, API, 워커를 실행한다. 동시에 같은 PR을 요청한 뒤 SHA를 변경하고, 프로젝트 권한을 회수해 결과 접근을 검사한다. 기본 테스트는 모의 OpenAI와 Actions로 불변식 후보 제안, 실행 요청, 결과 저장과 재조회를 확인한다.

실제 변경을 검증하려면 위 명령에 `--live-sandbox-pr 25`처럼 현재 열려 있는 팀 샌드박스 PR 번호를 추가한다. 이 모드는 로그인된 GitHub CLI로 해당 저장소를 읽고, 실제 커밋 SHA·변경 파일 수·보고서 표시·두 번째 요청의 리뷰 ID를 대조한다. 로그인 공급자의 응답은 계속 로컬 테스트 값을 사용한다. GitHub 댓글과 원격 테스트 실행은 꺼져 있다.
