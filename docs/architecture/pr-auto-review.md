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
- 실패 코멘트: 첫 줄이 `<!-- pr-review:failure -->`이다. "지적 없음"이 아니라 리뷰를 끝내지 못했다는 뜻이다. 실행 링크와 흔한 원인(시크릿 없음·만료, 사용량 한도, 55분 timeout, 이전 리뷰 수집 실패, 요약 미게시)이 적힌다. 원인을 해결하고 `/review`를 다시 단다.
- 재리뷰에서는 이전 지적이 해결됐으면 "해결됨", 남아 있으면 인라인을 다시 달지 않고 "유지"로 요약에만 적는다. 쓰기 권한자가 스레드를 resolve하거나 답글로 반박한 지적은 작성자 판단으로 보고 다시 꺼내지 않는다.
- 리뷰는 required check가 아니다. merge를 막지 않는다.

## 리뷰 기준 바꾸기

리뷰 기준은 `.claude/skills/pr-review/`(영역별 체크리스트는 `references/`)와 `AGENTS.md`다. 이 파일들은 PR 문맥에서 항상 develop 것으로 복원되므로, 기준을 바꾸는 PR은 **병합된 뒤부터** 적용된다. 그 PR 자신의 리뷰는 이전 기준으로 돈다. 워크플로우 파일 자체를 바꾸는 PR은 그 PR의 실행부터 바뀐 워크플로우가 쓰인다.

## 알려진 한계

- 병합 전에는 CI에서만 확인되는 항목이 검증되지 않았다. 첫 실행에서 확인한다.
  - `CLAUDE_CODE_SUBPROCESS_ENV_SCRUB=1`에서도 `gh`가 토큰을 유지하는지.
  - 여러 줄 `gh pr comment --body '…'`가 `dontAsk` 허용 목록을 통과하는지.
  - 서브에이전트가 허용된 Bash 도구를 물려받는지.
- 이 PR의 자동 실행은 develop에 스킬이 아직 없어 실패한다. 첫 실전 검증은 병합 뒤 열려 있는 PR #29 또는 #28에 `/review`를 다는 것이다.
- diff 밖 줄이거나 `--summary-only`·dispatch라서 요약에만 실린 지적은 인라인 스레드가 없다. 그래서 resolve·답글로 "작성자 판단" 표시를 할 수 없다.
- guard·history 단계의 `persist-credentials: false` + 인증 없는 `git fetch`로 develop을 받는 방식은 저장소가 public인 동안만 동작한다.
- 이전 리뷰 수집(GraphQL)은 스레드 100개, 스레드당 코멘트 50개까지만 본다.
- Re-run jobs는 재리뷰 수단으로 권하지 않는다. 이벤트 SHA가 어긋날 수 있다.
