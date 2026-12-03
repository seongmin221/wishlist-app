# ADR-031: develop 대상 PR을 Claude로 자동 리뷰한다

> 상태: **확정** · 날짜: 2026-12-03 · 영역: **프로젝트 공통**

## 맥락

PR마다 로컬 세션에서 `/code-review` 등을 직접 돌리고 결과를 `docs/history/**`에 "리뷰 반영"으로 남겨 왔다. 리뷰를 시작하는 일이 사람 손에 달려 있어 맥이 꺼져 있으면 놓치고, PR에는 결과가 남지 않는다. 이 저장소의 client PR은 보통 +9k~+17k줄, server PR은 +2.6k~3.2k줄이라 단일 에이전트 리뷰로는 노이즈와 누락이 모두 생긴다.

## 결정

- GitHub Actions에서 `anthropics/claude-code-action`(커밋 SHA 고정)과 프로젝트 스킬 `.claude/skills/pr-review/`로 리뷰한다. 구독 토큰(`CLAUDE_CODE_OAUTH_TOKEN`)을 쓰고 Claude GitHub App은 설치하지 않는다.
- 자동 리뷰는 develop 대상 PR의 `opened`·`reopened`·`ready_for_review`에서 한 번 돈다. 재리뷰는 쓰기 권한자의 `/review` 코멘트, 예비로 `workflow_dispatch`다. fork PR은 리뷰하지 않는다.
- 변경 영역(server·client·docs·규칙 준수)마다 리뷰어를 띄우고, 큰 PR은 하위 영역·파일 묶음으로 더 나눈다. 지적마다 검증자가 다시 확인해 확정된 것만 P0~P2 등급으로 올린다. 검증은 등급 높은 순 최대 10건이다.
- Claude가 직접 게시하되 `--permission-mode dontAsk`, 허용·금지 도구 목록, `CLAUDE_CODE_SUBPROCESS_ENV_SCRUB`로 동작을 읽기와 PR 코멘트로 제한한다. 이전 리뷰 자료는 workflow step이 JSON으로 미리 모아 넘기고, 외부인 코멘트 본문은 넘기지 않는다.
- 리뷰 기준(`.claude/`·`CLAUDE.md`·`AGENTS.md`)은 항상 develop 것만 쓴다. 리뷰 기준을 바꾸는 PR은 병합된 뒤부터 적용된다.
- 리뷰는 required check가 아니며 merge를 막지 않는다. 실패는 PR 실패 코멘트와 요약 게시 확인 step으로 "지적 없음"과 구분한다.
- 첫 실전 검증은 병합 뒤 열려 있는 PR에 `/review`를 달아 한다.

세부 설계는 [자동 PR 리뷰 설계](../../../superpowers/specs/2026-12-02-auto-pr-review-design.md), 사용법은 [PR 자동 리뷰](../../../architecture/pr-auto-review.md)에 둔다.

## 대안

| 선택 | 채택한 안 | 제외한 안 |
| --- | --- | --- |
| 실행 위치 | GitHub Actions | 로컬 감시 스크립트(맥·세션이 꺼지면 놓침), Codex 자동 리뷰(프롬프트·범위 조정 어려움) |
| 스킬 | 공식 `code-review`를 프로젝트 스킬로 가져와 수정 | 공식 플러그인 그대로(재리뷰 막힘, 영어), 단일 에이전트 직접 작성(검증 없어 노이즈) |
| 큰 PR | 영역·파일 묶음 분할 + 검증 상한 + timeout | 리뷰어당 약 3천 줄 제한(일부 미리뷰), 상한 초과 시 건너뜀 |
| 게시 | Claude 직접 게시 + strict 권한 + env scrub | Claude는 JSON만 내고 step이 게시(게시 스크립트 필요) |
| 첫 검증 | 병합 뒤 다음 PR | `.claude-pr/` 사본을 읽는 예외 경로(한 번만 쓰는 경로가 남음) |

## 결과

- PR을 올리면 맥과 무관하게 리뷰가 돌고 결과가 PR에 남는다.
- 같은 스킬을 로컬에서 `/pr-review <PR 번호>`로 쓸 수 있다.
- 병합 전에는 실전 검증이 없다. `CLAUDE_CODE_SUBPROCESS_ENV_SCRUB` 아래 `gh` 동작 등 CI에서만 확인되는 항목이 첫 실행까지 남는다.
- 시크릿 토큰은 약 1년마다 갱신해야 한다.
- `AGENTS.md` 커밋 category의 platform에 `ci`를 추가했다.
