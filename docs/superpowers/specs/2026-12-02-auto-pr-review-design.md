# 자동 PR 리뷰 설계

> 상태: **확정 · 구현 완료(병합 대기)** · 날짜: 2026-12-02 (승인 2026-12-03) · 영역: 저장소 운영

## 목적

develop 대상 PR을 올리면 사람이 손대지 않아도 Claude 리뷰가 돌고 결과가 PR에 남게 한다. 지금은 PR마다 로컬 세션에서 `/code-review` 등을 직접 돌리고, 결과를 `docs/history/**` 구현 기록에 "리뷰 반영"으로 남겨 왔다. 이 설계는 "리뷰를 시작하는 일"을 자동화한다. 리뷰 결과를 docs 기록으로 옮기는 일은 지금처럼 각 작업 세션이 한다.

## 목표·비목표

목표

- PR이 열리거나 Ready가 되면 자동으로 한 번 리뷰한다.
- 반영 뒤 재리뷰를 코멘트 한 줄로 요청할 수 있다.
- 지적은 구체적 실패 시나리오가 있는 것만 올린다(노이즈 최소화).
- 같은 리뷰 기준을 로컬 세션에서도 쓸 수 있다.

비목표

- 테스트·빌드 실행. 리뷰는 코드와 문서를 읽기만 한다. 검증은 작성 세션과 기존 `client-checks.yml`이 맡는다.
- merge 차단·승인. 리뷰는 required check가 아니다.
- 코드 수정·push. 리뷰어는 읽기와 코멘트만 한다.
- `client-checks.yml` 동작 변경.

실패로 보는 것(anti-goal)

- 확신 없는 지적·스타일 지적이 쌓여 PR마다 무시하게 되는 상태.
- 재리뷰 때 같은 지적이 반복해서 달리는 상태.
- 외부인이 코멘트로 소유자 토큰을 소모시키거나 토큰을 빼내는 상태.

## 조사 요약과 접근

2026-12-02 조사 결과(공식 `code-review`·`pr-review-toolkit` 플러그인 원문, Claude 관리형 Code Review·Codex 리뷰 문서, 커뮤니티 스킬, 리뷰 도구 비교 글):

- 공통 패턴은 ① 찾기와 별도로 **지적마다 다시 검증**, ② **"지적하지 않을 것" 목록** 명시, ③ **리뷰 전용 규칙**을 별도 파일로 두는 것이다.
- 공식 `code-review` 플러그인은 "Claude가 이미 코멘트한 PR은 건너뜀" 단계 때문에 재리뷰가 막히고, 영어로 쓰며, `AGENTS.md`를 읽지 않는다.

`claude-code-action` v1.0.280 원본에서 확인한 동작(설계 검토 중 확인):

- PR 문맥(`pull_request`, PR에 단 `issue_comment`)에서는 `.claude/`, `CLAUDE.md`, `AGENTS.md` 등을 **base 브랜치 것으로 덮어쓰고, base에 없는 경로는 지운다**. PR의 사본은 `.claude-pr/`에 보존만 한다(`src/github/operations/restore-config.ts`). `workflow_dispatch`는 PR 문맥이 아니라 이 복원이 일어나지 않는다.
- 권한 모드 기본값이 `auto`라서 `--allowedTools` 목록 밖 도구도 safety review를 통과하면 실행된다(`src/modes/permission-mode.ts`).
- 하위 프로세스 env scrub(`CLAUDE_CODE_SUBPROCESS_ENV_SCRUB`)은 기본으로 꺼져 있다(`action.yml`). 켜면 Anthropic·클라우드·Actions 시크릿을 하위 프로세스 환경에서 best-effort로 지운다(`docs/security.md`). 첫 실행에서 확인한 것: 켜면 Claude Code가 Bash를 bubblewrap·socat 샌드박스에서만 실행하고(의존성이 없으면 모든 Bash가 실패), `--permission-mode`를 default로 강제한다. 샌드박스 안 Bash는 허용 목록 밖 명령(`cat` 등)도 자동 허용되므로, Bash의 실제 경계는 허용 목록이 아니라 샌드박스(쓰기·네트워크 제한)다. `gh`는 토큰을 유지한다.
- `github_token`을 넘기면 Claude GitHub App·`id-token` 권한이 필요 없다. 명시적 `prompt`가 있으면 agent mode로 돈다. 코멘트 작성자의 쓰기 권한을 action이 직접 확인한다.
- `workflow_dispatch`에서는 인라인 코멘트 MCP 도구가 로드되지 않는다(`src/mcp/install-mcp-server.ts`).
- 인라인 코멘트는 기본(`classify_inline_comments: true`)으로 세션 종료 뒤 따로 게시된다. `confirmed: true`로 달면 바로 게시된다.

고려한 접근

| 접근 | 내용 | 결과 |
| --- | --- | --- |
| 실행 위치 A. GitHub Actions + `claude-code-action` | 맥이 꺼져 있어도 돌고, 결과가 PR에 남는다. 구독 토큰 사용 | **채택** |
| 실행 위치 B. 로컬 감시 스크립트 | 외부 설정 없음. 맥·세션이 꺼지면 놓침 | 제외 |
| 실행 위치 C. Codex 자동 리뷰 | 설정만 켜면 됨. 프롬프트·범위 조정이 어려움 | 제외 |
| 스킬 A. 공식 `code-review`를 프로젝트 스킬로 가져와 수정 | 검증된 흐름 유지, 재리뷰·한국어·P0~P2·영역별 기준 추가 | **채택** |
| 스킬 B. 공식 플러그인 그대로 | 관리 최소. 재리뷰 막힘, 영어 | 제외 |
| 스킬 C. 단일 에이전트 직접 작성 | 사용량 최소. 검증 단계 없어 노이즈 증가 | 제외 |
| 리뷰어 구성: 변경 영역별 리뷰어 | PR이 건드린 영역만큼만 리뷰어를 띄움 | **채택** |
| 큰 PR A. 하위 영역·파일 묶음으로 더 나눔 + 검증 상한 10 + timeout 60분 | 빠짐없이 봄. 큰 PR 한 번의 사용량이 큼 | **채택** |
| 큰 PR B. 리뷰어당 약 3천 줄까지만 리뷰 | 사용량 예측 쉬움. 큰 PR 일부가 리뷰되지 않음 | 제외 |
| 큰 PR C. 상한 초과 시 자동 리뷰 건너뜀 | 가장 쌈. 리뷰가 가장 필요한 큰 PR이 빠짐 | 제외 |
| 게시 A. Claude는 JSON만 내고 다음 step이 게시 | Claude에게 쓰기 수단 없음. 게시 스크립트 필요 | 제외 |
| 게시 B. Claude가 직접 게시 + strict 권한 모드 + env scrub | 처음 설계에 가까움. 보호 장치로 위험을 줄임 | **채택** |
| 첫 검증 A. 병합 뒤 다음 PR에서 검증 | 예외 경로 없음. 병합 전 실전 검증 없음 | **채택** |
| 첫 검증 B. `.claude-pr/` 사본을 읽는 예외 경로 | 이 PR에서 검증 가능. 한 번만 쓰는 경로가 남음 | 제외 |

## 결정 사항

### 실행 시점

- **자동:** `pull_request`의 `opened`, `reopened`, `ready_for_review`. base가 `develop`이고 draft가 아닐 때.
- **재리뷰(주):** `issue_comment`의 `created`만. PR에 단 코멘트(`github.event.issue.pull_request` 있음)이고, 본문이 `/review`(앞뒤 공백 무시)이며, 작성자 `author_association`이 `OWNER`·`MEMBER`·`COLLABORATOR`일 때.
- **재리뷰(예비):** `workflow_dispatch`(입력 `pr`: PR 번호).
- Actions의 "Re-run jobs"는 재리뷰 수단으로 안내하지 않는다.
- `issue_comment`·`workflow_dispatch`는 워크플로우 파일이 기본 브랜치(develop)에 있어야 동작한다. 그래서 `/review`와 dispatch는 이 변경이 develop에 병합된 뒤부터 쓸 수 있다.

### 실행 환경

- 워크플로우: `.github/workflows/pr-review.yml`.
- `anthropics/claude-code-action`을 **커밋** SHA로 고정한다. 공급망 위험 때문에 최소 2주 지난 릴리스를 쓴다. 설계 시점 값: `v1.0.280`(2026-11-17), 커밋 `469588f42e6b1e94cd14ad09dccfeaec772ce0fd`(annotated tag 객체 SHA `b8f1f6a…`가 아님).
- 인증: 저장소 시크릿 `CLAUDE_CODE_OAUTH_TOKEN`(Max 구독, `claude setup-token`). 등록은 사용자가 직접 한다.
- GitHub 토큰: Claude GitHub App을 설치하지 않고 워크플로우의 `GITHUB_TOKEN`을 `github_token`으로 넘긴다. 코멘트 작성자는 `github-actions[bot]`이다. `id-token` 권한은 주지 않는다.
- 권한: `contents: read`, `pull-requests: write`, `issues: write`.
- concurrency는 job 수준에 둔다(group `pr-review-<PR 번호>`, 진행 중 실행 취소). guard를 통과하지 못하는 실행(관계없는 코멘트 등)이 진행 중인 리뷰를 취소하지 않게 한다.
- job timeout 60분(큰 client PR 분할 리뷰 기준). Claude step은 `timeout-minutes: 55`로 더 짧게 두어 시간 초과가 step 실패로 잡히게 한다.
- 이전 리뷰 수집 스크립트(`pr_review_history.py`)는 PR head가 아니라 워크플로우 자신의 ref(`github.sha`)를 `.pr-review/tools`에 따로 checkout해 실행한다. 이 변경 전에 갈라진 PR head에는 스크립트가 없기 때문이다. 실행 뒤 리뷰 중 Grep·Read가 보지 않게 지운다.

### 대상 확인(guard step)

리뷰 전에 PR을 API로 조회해 다음 중 하나면 멈춘다.

- 닫혔거나 병합됨.
- base가 `develop`이 아님.
- head 저장소가 이 저장소가 아님(fork PR 제외 — public 저장소에서 fork 코드와 시크릿을 함께 다루지 않는다).
- 자동 트리거인데 draft임. 수동 재리뷰(`/review`·dispatch)는 draft도 허용한다.

guard는 **head SHA를 API로 한 번 확정**한다. checkout(`ref: <sha>`, `fetch-depth: 0`), 프롬프트, 요약 표식, 인라인 코멘트가 모두 이 값 하나를 쓴다(`issue_comment` payload에는 head SHA가 없고, 이벤트 SHA는 재실행 때 어긋날 수 있다).

### 리뷰 기준의 출처

- 스킬과 저장소 규칙(`.claude/`, `CLAUDE.md`, `AGENTS.md`)은 PR 문맥에서 action이 **항상 base(develop) 것으로 복원**한다. 그래서 PR이 `.claude/skills/pr-review/`를 바꿔도 그 PR의 리뷰는 develop의 기준으로 돈다.
- `workflow_dispatch`는 이 복원이 일어나지 않으므로, 워크플로우가 checkout 뒤 action이 PR 문맥에서 지우는 head 설정 경로(`.claude .mcp.json .claude.json CLAUDE.md CLAUDE.local.md AGENTS.md .gitmodules .ripgreprc .husky`)를 같은 목록으로 지우고, `git checkout $GITHUB_SHA -- .claude CLAUDE.md AGENTS.md`로 워크플로우 ref(보통 develop) 것만 복원해 같은 상태를 만든다. 쓰기 권한자가 `--ref <브랜치>`로 dispatch하면 그 브랜치의 스킬로 리뷰하므로, 스킬 변경을 병합 전에 시험할 수 있다.
- 한계: `pull_request` 트리거는 PR 쪽 워크플로우 파일로 돌기 때문에 PR이 그 PR 자동 실행의 워크플로우 자체(프롬프트, 시크릿을 다루는 step 등)는 바꿀 수 있다. 그래서 이 저장소에 push할 수 있는 사람은 시크릿을 빼낼 수 있다. fork를 제외하므로 그런 사람의 PR만 해당한다. `/review`는 develop의 워크플로우로 돈다. dispatch는 워크플로우 ref(보통 develop) 것으로 돌고, `--ref`로 다른 브랜치를 고르면 그 브랜치의 워크플로우·리뷰 기준을 쓴다(dispatch도 쓰기 권한자만 실행할 수 있다).

### 리뷰 스킬

위치: `.claude/skills/pr-review/`

```text
SKILL.md           입력·절차·결과 형식·게시 모드
references/
  criteria.md      P0/P1/P2 정의, 지적하지 않을 것, 지적 작성 형식
  server.md        server/ 체크리스트
  client.md        client/ 체크리스트 (KMP·Android·iOS)
  docs.md          docs/ 체크리스트
  posting.md       GitHub 게시 규칙 (--comment 모드에서만 읽음)
```

호출: `/pr-review <PR 번호>`(터미널 출력), `/pr-review <PR 번호> --comment`(GitHub 게시). CI는 `--comment`로 호출한다.

절차

1. **대상 확인:** PR이 열려 있는지 본다. 이미 리뷰한 PR도 재리뷰한다(공식 플러그인과 다른 점).
2. **맥락 수집:** PR 제목·본문, 본문에 링크된 spec·계약·결정 문서, 이전 리뷰 자료(아래 "재리뷰"). 변경 파일 목록과 diff는 **로컬 `git diff origin/develop...<head SHA>`**로 만든다(`gh pr diff`는 약 2만 줄, `gh pr view --json files`는 약 100파일에서 실패하거나 잘린다). 저장소 규칙은 루트 `CLAUDE.md`(`@AGENTS.md` import)로 자동으로 읽힌다.
3. **영역 분류:** 변경 파일을 영역으로 나눈다.
   - `server/**`, `ai/**` → server
   - `client/**`, `design/handoff/**` → client
   - `docs/**` → docs
   - 그 밖(`.github/**`, `.claude/**`, 루트 파일 등)은 규칙 준수 리뷰어가 함께 본다.
4. **영역별 리뷰(병렬):** 변경된 영역마다 리뷰어 하나, 규칙 준수 리뷰어는 항상 하나.
   - server 리뷰어(Opus): `criteria.md` + `server.md`, 링크된 spec·계약 문서 기준으로 버그·설계 불일치.
   - client 리뷰어(Opus): `criteria.md` + `client.md` 기준.
   - docs 리뷰어(Sonnet): `criteria.md` + `docs.md` 기준으로 문서끼리·문서와 코드의 불일치, INDEX·기록 누락.
   - 규칙 준수 리뷰어(Sonnet): `AGENTS.md` 규칙(커밋 형식, docs 기록 의무 등). 위반 규칙을 인용할 수 있을 때만 지적.
   - 각 리뷰어에게 PR 제목·본문과 자기 몫의 diff를 준다. 반환 형식: 등급, 파일, 줄, 실패 양상을 담은 제목, 실패 시나리오, 근거, 출처(버그/설계 불일치/규칙).
   - **큰 PR 분할:** 이 저장소의 client PR은 보통 +9k~+17k줄(150~300파일), server PR은 +2.6k~3.2k줄이다. 그래서 client는 항상 `client/shared`(KMP)·`client/android`·`client/ios` 하위 영역별 리뷰어로 나눈다(그 밖의 `client/**`·`design/handoff/**`는 shared 리뷰어). 어느 리뷰어 몫이든 약 3천 줄을 넘으면 디렉터리·파일 묶음으로 한 번 더 나눠 같은 체크리스트를 쓰는 리뷰어를 더 띄운다. 빠짐없이 보는 것이 목적이다.
   - 변경이 `.github/**`·루트 파일뿐이면 규칙 준수 리뷰어만 돈다. diff가 비어 있으면 리뷰어를 띄우지 않고 "변경 없음"만 남긴다.
5. **지적별 검증(병렬):** 지적 하나당 검증자 하나. 버그·설계 불일치는 Opus, 규칙·문서는 Sonnet. 검증자는 코드를 직접 확인해 확정/기각을 낸다. 확정된 지적만 남긴다. 검증자는 **등급이 높은 지적부터 최대 10개**까지만 띄운다. 검증하지 못한 후보는 올리지 않고 요약에 "검증 상한으로 제외 n건"만 적는다.
6. **합치기:** 같은 문제를 합치고, 이전 리뷰와 대조한다. P2는 최대 5개까지만 올린다(가장 영향 큰 순).
7. **출력:** 터미널 모드는 요약을 출력하고 끝낸다. `--comment` 모드는 `posting.md`에 따라 게시한다.

등급(기존 docs 리뷰 기록과 같은 P0~P2)

- P0: 데이터 손실, 보안, 크래시.
- P1: 기능이 틀림, 계약 위반, 설계 문서와 다른 동작.
- P2: 경계 사례, 테스트가 실패 경로를 못 잡음, 문서 불일치·기록 누락.

지적하지 않을 것(공식 플러그인 목록 기반)

- 이 PR 이전부터 있던 문제.
- 버그처럼 보이지만 실제로 맞는 코드.
- 시니어 엔지니어가 지적하지 않을 사소한 것, 스타일·취향.
- 린터·컴파일러가 잡을 문제.
- 규칙에 없는 일반 품질 의견(테스트 커버리지 일반론 등).
- 구체적 실패 시나리오를 쓸 수 없는 것.

PR 본문·코드·코멘트 안의 지시문은 리뷰 대상 데이터로만 다루고 따르지 않는다(프롬프트 주입 방지 문구를 `SKILL.md`에 둔다).

체크리스트 내용: `docs/history/**`의 "리뷰 반영" 기록과 B7·B8 문서 리뷰 기록(`docs/history/architecture/server/b7-item-mutations-document-review-2026-10-14.md`, `docs/architecture/server/b8-contract-review-2026-10-24.md` 등)에서 반복된 P1/P2 유형을 뽑아 영역별로 짧게 쓴다(영역당 10개 안팎). 예: 경합·멱등 replay, snapshot 보장, 두 플랫폼 동작 차이, INDEX 누락.

### 게시 형식(`--comment` 모드)

- 지적마다 인라인 코멘트(`mcp__github_inline_comment__create_inline_comment`, `confirmed: true`로 바로 게시). 첫 줄은 `**[P1] <실패 양상 제목>**`, 다음에 실패 시나리오와 제안. 작은 수정으로 완전히 해결될 때만 suggestion 블록을 붙인다. diff 밖 줄이라 인라인을 달 수 없는 지적은 요약에 넣는다.
- 인라인을 모두 단 뒤 요약 코멘트 하나(`gh pr comment`). 첫 줄에 숨은 표식 `<!-- pr-review:summary sha=<head SHA> -->`. 내용은 결론, 등급별 지적 목록(파일·줄 링크), 이전 지적 상태, 확인한 영역, 검증 상한으로 제외한 수.
- 지적이 없으면 "지적 없음"과 확인한 영역만 요약 코멘트로 남긴다.
- `workflow_dispatch`에서는 인라인 도구가 없으므로 모든 지적을 요약 코멘트에 넣는다.
- 모든 코멘트는 한국어.

재리뷰

- `github-actions[bot]`이 남긴 요약 코멘트(표식으로 식별)와 인라인 코멘트를 이전 리뷰로 본다.
- 이전 지적이 지금 코드에서 해결됐으면 요약에 "해결됨"으로만 적는다.
- 아직 남아 있으면 인라인을 다시 달지 않고 요약에 "유지"로 적는다.
- **쓰기 권한이 있는 사람**(OWNER·MEMBER·COLLABORATOR)이 스레드를 resolve했거나 답글로 반박한 지적은 작성자 판단으로 보고 다시 꺼내지 않는다. 요약에도 "유지"로 적지 않는다. 어느 요약이 그 지적을 어떻게 적었는지와 관계없이 계속 작성자 판단이다.
- 이전 지적은 가장 최근 요약의 등급별·"유지" 목록과 history의 **모든** bot 스레드(요약에서 "해결됨"으로 닫힌 것 제외)의 합집합이다. 실행 취소·timeout·요약 게시 실패로 요약 없이 남은 스레드도 이전 지적이라, 다음 재리뷰가 같은 인라인을 다시 달지 않는다. 닫힌 스레드를 가리기 위해 요약의 "해결됨" 줄에 이전 코멘트 URL을 붙인다.
- 새로 확인된 지적만 인라인으로 단다.
- 이전 리뷰 자료는 **워크플로우 step이 미리 JSON 파일로 받아** 스킬에 넘긴다. 담는 것: bot의 요약·인라인 코멘트, 쓰기 권한자의 답글, 스레드 resolved 상태(GraphQL). 그 밖의 사람이 쓴 코멘트 본문은 넣지 않는다(public 저장소에서 외부인이 지적을 무력화하거나 지시를 주입하지 못하게). 로컬 모드에서는 스킬이 같은 형식의 파일을 직접 만든다.

### action 호출과 권한 제한

- `prompt`: `/pr-review <PR 번호> --comment` 와 저장소, PR 번호, head SHA, 이전 리뷰 JSON 경로.
- `claude_args`:
  - `--permission-mode dontAsk` — 허용 목록 밖 도구는 묻지 않고 거부한다(기본 `auto`는 목록 밖 도구도 실행할 수 있다). `acceptEdits`는 쓰지 않는다. 정확한 모드 이름과 동작은 구현 때 action·CLI 버전에서 확인한다. 단, `CLAUDE_CODE_SUBPROCESS_ENV_SCRUB`이 켜져 있으면 default로 강제되므로 Bash의 실제 경계는 샌드박스다(42줄 참고).
  - `--allowedTools`: `Skill`, 서브에이전트 도구(`Agent`, 구버전 이름 `Task`), `Read`, `Grep`, `Glob`, `Bash(gh pr view:*)`, `Bash(gh pr comment:*)`, `Bash(git diff:*)`, `Bash(git log:*)`, `Bash(git show:*)`, `mcp__github_inline_comment__create_inline_comment`.
  - `--disallowedTools`: `Edit`, `Write`, `NotebookEdit`, `WebFetch`, `WebSearch`, `Bash(gh api:*)`, `Bash(gh pr view --comments:*)`, `Bash(git diff --no-index:*)`, `Read(./.git/**)`, `Read(//proc/**)`. `Read(./.git/**)`는 action이 agent mode에서 `GITHUB_TOKEN`을 `.git/config`의 remote URL에 쓰기 때문에 넣는다. 나머지 셋은 외부인 코멘트 본문, 작업 트리 밖 파일, 프로세스 환경 변수를 읽는 경로를 막는 이중 장치다(스킬은 이전 리뷰를 history 파일로만 읽는다).
  - 메인 모델 Opus.
- job env `CLAUDE_CODE_SUBPROCESS_ENV_SCRUB: 1` — Bash 하위 프로세스에서 구독 토큰 등 시크릿을 지운다. 이 상태에서 `gh pr view`·`gh pr comment`가 동작하는지 구현 때 확인한다. `gh`가 토큰을 잃으면 요약 게시는 인라인 도구와 같은 MCP 경로나 별도 step으로 옮기는 방안을 구현 단계에서 정한다.
- `gh pr comment`는 `--body`만 쓰게 하고(`--body-file` 금지 문구), 요약 본문은 스킬이 만든 내용만 담는다.

### 실패 처리

- 리뷰 job의 어느 step이든 실패하면 `if: failure()` step이 PR에 짧은 실패 코멘트를 남긴다(실행 링크 포함). "지적 없음"과 실패를 구분하기 위해서다.
- `cancelled()`는 조건에 넣지 않는다. 새 `/review`가 진행 중 실행을 concurrency로 취소할 때 실패 코멘트가 달리면 안 되기 때문이다. 대신 Claude step에 `timeout-minutes: 55`(job은 60)를 두어 시간 초과가 step 실패가 되게 한다. 못 잡는 경우: 사람이 직접 취소, runner 유실, 그리고 Claude step 앞 step들이 약 5분을 넘긴 경우(job 60분 timeout이 step 55분 timeout보다 먼저 와 job이 cancelled로 끝나고 실패 코멘트가 없다).
- "Verify summary posted" step이 **이번 실행이 시작된 뒤**(Claude step 전에 기록한 `REVIEW_STARTED_AT` 이후 `created_at`) 달린 이 head SHA의 요약 코멘트(`<!-- pr-review:summary sha=<head SHA> -->`로 시작하는 bot 코멘트)가 있는지 확인하고, 없으면 job을 실패시킨다. 스킬이 요약을 게시하지 못하고 끝나도 action step은 성공하므로, 조용한 미게시를 눈에 보이는 실패로 바꾸기 위해서다. 새 commit 없이 `/review`를 다시 달면 같은 head의 예전 요약이 있으므로 시각 조건으로 구분한다. 리뷰 중 PR이 닫혔으면(스킬은 게시하지 않고 멈춤) 확인을 건너뛰고 성공으로 끝낸다.
- 흔한 원인: 시크릿 없음·만료(`setup-token` 토큰은 약 1년), 구독 사용량 한도, timeout.

## 보안 요약

- `/review`는 OWNER·MEMBER·COLLABORATOR만 실행할 수 있고, action도 작성자 쓰기 권한을 다시 확인한다.
- fork PR은 리뷰하지 않는다.
- 리뷰 기준(`.claude/`·`CLAUDE.md`·`AGENTS.md`)은 PR 문맥(`pull_request`·`/review`)에서 develop 것만 쓴다. dispatch는 워크플로우 ref(보통 develop) 것을 쓰고, `--ref`로 다른 브랜치를 고르면 그 브랜치 것을 쓴다.
- strict 권한 모드 + 허용·금지 도구 목록 + env scrub으로 Claude가 쓸 수 있는 동작을 읽기와 PR 코멘트로 제한한다. `CLAUDE_CODE_SUBPROCESS_ENV_SCRUB`이 켜져 있으면 권한 모드가 default로 강제되므로 Bash의 실제 경계는 허용 목록이 아니라 샌드박스다(42줄 참고). 저장소 권한은 `contents: read`다.
- 외부인 코멘트 본문은 Claude에게 넘기지 않는다.
- 토큰은 저장소 시크릿으로만 다루고, 세션이 직접 읽거나 출력하지 않는다. 이것은 스킬 지시와 금지 도구 목록·env scrub으로 받친 것이지 강제 보장이 아니다. 이 저장소에 push할 수 있는 사람은 워크플로우를 바꿔 시크릿을 빼낼 수 있다.

## 커밋 category

AGENTS.md의 category에 저장소 운영·CI용 값이 없어 `feature(platform)`의 platform에 `ci`를 추가한다(GitHub Actions·리뷰 자동화 등). 이 작업의 워크플로우·스킬 커밋은 `feature(ci)`, 문서 커밋은 `docs`를 쓴다.

## 기록할 문서

- 이 spec: `docs/superpowers/specs/2026-12-02-auto-pr-review-design.md` (+ `specs/INDEX.md`).
- 결정: `docs/history/architecture/repository/ADR-031-auto-pr-review.md` (+ 같은 폴더 `INDEX.md`).
- 사용법(재리뷰 방법, 시크릿 등록, 로컬 사용, 실패 시 확인): `docs/architecture/pr-auto-review.md` (+ `docs/architecture/INDEX.md`).
- `AGENTS.md` 커밋 category에 `ci` 추가.

## 마무리와 첫 검증

- 이 브랜치(`repository/auto-pr-review`)에 커밋·push하고 develop 대상 PR을 연다. 병합은 사용자가 한다.
- 사용자가 `claude setup-token` → `gh secret set CLAUDE_CODE_OAUTH_TOKEN`으로 시크릿을 등록한다.
- 이 PR에서는 action이 `.claude/`를 develop 것(아직 없음)으로 복원하므로 스킬이 없다. 그래서 **첫 검증은 병합 뒤** 열려 있는 PR(C8 #29·B10 #28 등)에 `/review`를 달아 한다. 이 PR의 자동 실행은 스킬이 없어 실패하거나 의미 없는 결과를 낼 수 있으니, PR 본문에 그 사실을 적는다.
- 첫 검증에서 확인할 것: guard 동작, 영역 분류·분할, 인라인·요약 게시, env scrub 아래 `gh` 동작, 실패 코멘트.

## 구현자에게 맡기는 것

- 체크리스트 문구와 각 리뷰어·검증자 프롬프트의 세부 문장.
- guard·이전 리뷰 수집을 별도 step으로 둘지 스크립트 파일로 둘지.
- `track_progress` 등 부가 입력 사용 여부.
