# PR 자동 리뷰

develop 대상 PR을 Claude가 자동으로 리뷰하는 장치의 사용법이다. 결정 배경은 [ADR-031](../history/architecture/repository/ADR-031-auto-pr-review.md), 설계는 [설계 spec](../superpowers/specs/2026-12-02-auto-pr-review-design.md)에 있다.

구성 요소

- 워크플로우: `.github/workflows/pr-review.yml`
- 리뷰 스킬: `.claude/skills/pr-review/` (`SKILL.md`, `references/`)
- 스크립트: `.github/scripts/pr_review_guard.py`(대상 확인·head SHA 확정), `.github/scripts/pr_review_history.py`(이전 리뷰 수집)

## 언제 도는가

- 자동: base가 `develop`인 PR이 열리거나(`opened`), 다시 열리거나(`reopened`), Ready for review가 될 때. draft는 건너뛴다.
- 재리뷰: PR에 `/review`만 적은 코멘트를 단다. OWNER·MEMBER·COLLABORATOR만 가능하다. draft도 리뷰한다.
- 예비: `gh workflow run pr-review.yml -f pr=<PR 번호>`. 인라인 코멘트 없이 모든 지적을 요약 코멘트 하나에 담는다.
- fork PR, 닫힌 PR, base가 develop이 아닌 PR은 건너뛴다. 건너뛴 이유는 실행의 step summary에 남는다.
- Actions의 "Re-run jobs"는 쓰지 않는다. `/review`를 단다.
- `/review`와 dispatch는 이 워크플로우가 develop에 병합된 뒤부터 동작한다.

## 시크릿 등록

저장소 시크릿 `CLAUDE_CODE_OAUTH_TOKEN`이 필요하다. 사용자가 직접 등록한다.

```text
claude setup-token
gh secret set CLAUDE_CODE_OAUTH_TOKEN
```

`setup-token` 토큰은 약 1년마다 만료되므로 그때 다시 등록한다. 만료되면 실패 코멘트가 달린다.

## 로컬에서 쓰기

같은 스킬을 로컬 세션에서 쓸 수 있다.

- `/pr-review <PR 번호>`: 결과를 터미널에만 출력한다.
- `/pr-review <PR 번호> --comment`: GitHub에 게시한다.
- 이전 리뷰 자료는 스킬이 `.pr-review/history.json`(gitignore)에 직접 만든다.

## 결과 읽는 법

- 인라인 코멘트: 첫 줄이 `**[P0|P1|P2] <실패 양상 제목>**`이다. P0은 데이터 손실·보안·크래시, P1은 기능 오류·계약 위반·설계 불일치, P2는 경계 사례·테스트 누락·문서 불일치다.
- 요약 코멘트: 첫 줄이 숨은 표식 `<!-- pr-review:summary sha=<head SHA> -->`이다. 결론, 등급별 지적, 이전 지적 상태(해결됨·유지), 확인한 영역, 검증 상한으로 제외한 수를 담는다.
- 지적이 없으면 "지적 없음"과 확인한 영역만 요약으로 남는다.
- 실패 코멘트: 첫 줄이 `<!-- pr-review:failure -->`이다. "지적 없음"이 아니라 리뷰를 끝내지 못했다는 뜻이다. 실행 링크와 흔한 원인(시크릿 없음·만료, 사용량 한도, 55분 timeout, 이전 리뷰 수집 실패, 요약 미게시)이 적힌다. 원인을 해결하고 `/review`를 다시 단다. 요약 미게시는 **이번 실행이 시작된 뒤** 달린 이 head의 요약이 없다는 뜻이다(같은 head의 예전 요약은 세지 않는다). 리뷰 중 PR이 닫혔으면 실패로 보지 않는다.
- 재리뷰에서는 이전 지적이 해결됐으면 "해결됨", 남아 있으면 인라인을 다시 달지 않고 "유지"로 요약에만 적는다. 이전 지적은 가장 최근 요약의 지적 목록과, "해결됨"으로 닫히지 않은 모든 bot 인라인 스레드다(취소·timeout으로 요약 없이 남은 스레드 포함). 쓰기 권한자가 스레드를 resolve하거나 답글로 반박한 지적은 언제나 작성자 판단으로 보고 다시 꺼내지 않는다.
- 리뷰는 required check가 아니다. merge를 막지 않는다.

## 리뷰 기준 바꾸기

리뷰 기준은 `.claude/skills/pr-review/`(영역별 체크리스트는 `references/`)와 `AGENTS.md`다. 이 파일들은 PR 문맥에서 항상 develop 것으로 복원되므로, 기준을 바꾸는 PR은 **병합된 뒤부터** 적용된다. 그 PR 자신의 리뷰는 이전 기준으로 돈다. 워크플로우 파일 자체를 바꾸는 PR은 그 PR의 자동 실행(`pull_request`)에만 바뀐 워크플로우가 쓰인다. `/review`(`issue_comment`)는 항상 develop의 워크플로우·리뷰 기준으로 돈다. dispatch는 워크플로우 ref(보통 develop)의 워크플로우·리뷰 기준으로 돌고, `--ref`로 다른 브랜치를 고르면 그 브랜치 것을 쓴다.

## 알려진 한계

- 첫 실행(2026-12-04, PR #28)에서 확인한 것:
  - `CLAUDE_CODE_SUBPROCESS_ENV_SCRUB=1`이면 Claude Code가 Bash를 bubblewrap·socat 샌드박스에서만 실행한다. action은 `allowed_non_write_users`일 때만 이 의존성을 설치하므로 워크플로우가 직접 설치한다. 없으면 모든 Bash가 "Sandbox dependencies not available"로 실패한다.
  - 같은 조건에서 `--permission-mode`는 default로 강제되고, 샌드박스 안 Bash는 허용 목록 밖 명령(`cat` 등)도 자동 허용된다. `cd`를 앞에 붙인 명령은 거부된다. Bash의 실제 경계는 샌드박스다.
  - `gh`는 scrub 아래에서도 토큰을 유지한다.
  - `gh pr comment --body '…'` 본문에 줄바꿈 뒤 `#`(마크다운 제목)이 오면 Claude Code가 명령을 거부한다. 요약 형식은 제목 대신 굵은 글씨를 쓴다. 여러 줄 본문 자체는 통과한다.
  - 서브에이전트를 백그라운드로 띄우고 응답을 끝내면 세션이 끝나 리뷰가 게시되지 않는다. 스킬이 `run_in_background: false`를 요구한다.
- action은 Claude 출력 전체를 숨긴다. "Summarize Claude session" step이 도구 호출·오류 앞부분·최종 응답만 로그에 남기므로 실패 원인은 여기서 본다.
- 스킬을 고친 브랜치는 `gh workflow run pr-review.yml --ref <브랜치> -f pr=<번호>`로 병합 전에 시험할 수 있다(dispatch는 워크플로우 ref의 `.claude/`를 쓴다). PR·`/review` 실행은 항상 develop의 스킬을 쓴다.
- diff 밖 줄이거나 `--summary-only`·dispatch라서 요약에만 실린 지적은 인라인 스레드가 없다. 그래서 resolve·답글로 "작성자 판단" 표시를 할 수 없다.
- review job의 "Fetch develop" step은 `persist-credentials: false` checkout 뒤 인증 없는 `git fetch`로 develop을 받는다. 저장소가 public인 동안만 동작한다(guard·history 단계는 토큰으로 API를 부르므로 해당하지 않는다).
- 이 저장소에 push할 수 있는 사람은 시크릿(`CLAUDE_CODE_OAUTH_TOKEN` 등)을 빼낼 수 있다. 예를 들어 PR에서 워크플로우를 바꾸면 그 PR의 자동 실행이 바뀐 워크플로우로 돈다. fork 제외와 쓰기 권한자 확인은 외부인만 막는다.
- spec의 "세션이 토큰을 읽거나 출력하지 않는다"는 스킬 지시와 금지 도구 목록(`Read(./.git/**)`, `Read(//proc/**)`, `Bash(gh api:*)` 등), env scrub으로 받친 것이지 강제 보장이 아니다. prefix 규칙은 인자 순서가 다른 명령(예: `gh pr view <N> --comments`)까지 막지 못한다.
- 이전 리뷰 수집(GraphQL)은 스레드 100개, 스레드당 코멘트 50개까지만 본다.
- Re-run jobs는 재리뷰 수단으로 권하지 않는다. 이벤트 SHA가 어긋날 수 있다.
