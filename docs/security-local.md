# 보안 요약과 웹 보고서 로컬 검증

Docker Desktop의 Linux 컨테이너, Docker Compose v2, Git, Python 3.11 이상을 사용한다. 두 저장소를 같은 상위 폴더에 둔다. 기존 작업 폴더가 있다면 먼저 작업을 저장하고 해당 브랜치로 전환한다. 아래는 새 폴더에서 시작하는 PowerShell 예시다.

~~~powershell
git clone -b feat/security-review-summary https://github.com/dongguk-creative-fusion-2026/pr-guard-api.git
git clone -b feat/security-report https://github.com/dongguk-creative-fusion-2026/pr-guard-web.git
cd pr-guard-api
py -3 scripts/security_local.py up
py -3 scripts/security_local.py check 8
~~~

macOS와 Linux에서는 py -3 대신 python3을 사용한다. 8번이 닫혔다면 [공개 샌드박스의 열린 PR](https://github.com/dongguk-creative-fusion-2026/pr-guard-sandbox/pulls) 번호로 바꾼다. 첫 실행에는 이미지 빌드, 검사 도구 설치와 npm ci가 필요하다.

## Windows에서 실행하기

이전에 받은 실행 ZIP은 예전 커밋을 사용한다. 위 두 브랜치를 같은 상위 폴더에 준비하고 **pr-guard-api 폴더**의 실행 파일을 사용한다. 이전 구성으로 실행 중이라면 먼저 해당 구성의 종료 명령으로 서버를 내린다.

1. Docker Desktop 실행 후 Start.cmd를 연다. 빌드와 초기화가 끝나면 [CLI 홈](http://127.0.0.1:3000/)이 열린다.
2. Check.cmd를 열고 샌드박스 PR 번호를 입력한다. Enter만 누르면 8번을 사용한다. 분석과 일치 검증이 끝나면 보안 상세가 열린다.
3. Stop.cmd로 서버를 내린다. 데이터베이스 볼륨은 유지한다.

CLI 홈의 조회는 새 분석을 시작하지 않는다. 저장된 결과에서 보안 상세와 전체 보고서를 열 수 있다. 기존 프로젝트 화면은 [대시보드](http://127.0.0.1:3000/dashboard)에 남아 있다. Compose가 로컬 웹에만 PRGUARD_LOCAL_CLI=true를 설정한다. PRGUARD_INSTALLER_SHA256이 설정된 환경에서는 팀의 설치 페이지를 우선한다.

## 동작 범위

- up은 전용 PostgreSQL 볼륨을 만들고 API를 127.0.0.1:18081, 웹을 127.0.0.1:3000에 연결한다. 로컬 토큰과 DB 암호는 Git과 Docker 빌드에서 제외된 .env.security-local에 생성한다. DB 볼륨을 유지하는 동안 이 파일도 보존한다.
- 팀의 공개 샌드박스만 익명으로 접근할 수 있다. 다른 저장소는 서버의 기존 인증과 프로젝트 멤버십 검사를 거친다. 이 구성에는 개인 GitHub 토큰, OAuth 앱과 OpenAI 키를 전달하지 않는다.
- 등록 후 서버의 기존 폴링이 열린 PR을 분석할 수 있다. 외부 GitHub 조회와 패키지 검사는 네트워크와 호출 한도의 영향을 받는다. GitHub 댓글 게시와 원격 실행은 끈다. GitNexus는 기본 API 이미지에 없어 그래프 생성이 실패할 수 있다.
- check는 지정한 PR의 분석을 요청한다. 기존 결과가 있으면 재사용하며 최대 약 5분 동안 상태를 확인한다. 현재 커밋과 분석 ID가 같은지, 채팅과 JSON이 일치하는지, 웹의 보안 섹션에 해당 커밋과 건수, GuardDog 상태가 표시되는지 검사한다. 검사 실패를 정확히 표시해도 연동 검증은 통과할 수 있다.
- 로그는 py -3 scripts/security_local.py logs 로 본다. 종료는 py -3 scripts/security_local.py down 으로 하며 DB 볼륨은 유지된다. API 코드를 바꿨으면 up으로 다시 빌드한다.

## 저장된 결과만 읽기

~~~powershell
$env:PRGUARD_API_URL = "http://127.0.0.1:18081"
$pr = "https://github.com/dongguk-creative-fusion-2026/pr-guard-sandbox/pull/8"
py -3 cli/prguard.py review $pr --pretty
py -3 cli/prguard.py review $pr --chat
py -3 cli/prguard.py review $pr --json
~~~

터미널에서 --pretty를 사용하면 전체 판정, 보안 심각도, 상위 지적의 위치와 두 링크가 표시된다. Windows Terminal 등에서 색상이 자동으로 적용된다. NO_COLOR 환경 변수를 설정하면 색상을 끌 수 있다. --chat은 대화용 마크다운, --json은 자동화용이다. 기본 출력은 JSON이다.

review는 새 분석을 요청하지 않는다. 완료 시 채팅에는 심각도별 건수와 상위 두 항목, GuardDog 검사 상태, 보안 상세와 전체 보고서 링크가 나온다. 기존 DB와 AWS 출력도 유지된다. AI 추정은 포함 건수를 별도로 표기하고 반증된 지적은 합계에서 제외한다. SECURITY 지적 수와 패키지 위험 신호 수를 더하지 않는다.

JSON의 review.securitySummary에서 집계와 securityUrl을 읽는다. analyze와 result는 최상위에 securitySummary가 있다. 원본 findings 및 changeEvidence가 포함되므로 프로젝트 외부에 원문을 공유하지 않는다. 서버의 WEB_URL은 웹 주소여야 하며 로컬 외에서는 HTTPS를 사용한다. 과거 리뷰에 GuardDog 기록이 없으면 기록 없음으로 표시한다.

## 빠른 회귀 테스트

~~~powershell
py -3 -m unittest discover -s cli/tests -p "test_*summary.py"
cd ../pr-guard-web
npm.cmd ci
npm.cmd test
npm.cmd run build
node --test tests/cli-report.integration.mjs
~~~
