# B10 아카이브 전체 생명주기 구현 이력

> 2026-10-27 · 브랜치 `server/b10-archive-lifecycle` · 시작 develop `b795783`(PR #22 C5·#25 C7·#26 B9 병합 포함) · [계약](../../../architecture/server/archive-lifecycle-api.md) · [정책](../../product-planning/mvp/decisions/b10-archive-lifecycle-policy-2026-10-27.md) · [설계](../../../superpowers/specs/2026-10-27-b10-archive-lifecycle-design.md) · [계획](../../../superpowers/plans/2026-10-27-b10-archive-lifecycle.md)

## 범위

B10a ARC-01~05, B10b ARC-06, B10c ARC-07~09를 모두 구현했다. 생성만이 아니라 제목·전체 복원·전체 삭제까지 포함한다. 부분 복원·개별 후보 삭제·실행 취소는 만들지 않았다. 클라이언트 C11, 실제 클라우드 연결·배포·부하(B11)는 범위 밖이다. client/·design/handoff/는 수정하지 않았다.

## 수신과 baseline

`git fetch` 뒤 HEAD `b795783`이 origin/develop과 같고 working tree가 clean임을 확인했다. [로컬 테스트 환경](../../../architecture/server/local-test-environment.md) 첫 절의 Podman 명령(`./gradlew test --rerun-tasks`)으로 baseline 666 tests 중 664 통과·실패/오류 0·opt-in 2 skip(RealUrlPilot·PlaywrightRealBrowser), 13분 30초였다.

## 정책 조사와 결정

제품 문서([구매 결정 종료](../../../product/finish-a-purchase-decision.md), [아카이브와 삭제 안전장치](../../product-planning/mvp/decisions/archive-delete-safeguards.md), custom category·목적 삭제 결정)와 B3/B6/B7/B8/B9 인계를 대조해 남은 질문을 추렸다. 사용자에게 네 가지만 물었고 모두 권장안으로 확정했다: 분석 중 후보는 함께 아카이브하고 분석 중단, 진행 중 목적 30개면 복원 거절, 삭제된 custom category는 복원 때 재지정, 후보 500개 상한. 원래 목적 그대로 복원(수정 제목 미반영)·정렬·제목 규칙·삭제 범위·중복 재계산은 기존 결정에서 이어 온 구현자 판단으로 정책 문서 5~9에 기록했다.

## 구현

- **V24** `archives`(목적당 하나, purpose snapshot, candidate_count 1~500), `archive_items`(position·당시 표시 값·media 참조, cascade), `archive_receipts`(ARC-02/08 결과 body, archive FK 없음), `archive_deletion_receipts`.
- **app/archive**: `ArchiveCandidates`(ARC-01/02 공용 전체 후보·fingerprint), `ArchivePreviewService`, `ArchiveCreationService`, `ArchiveReadService`, `ArchiveTitleService`, `ArchiveRestorationService`(preview·restore), `ArchiveDeletionService`, `ArchiveRepository`, `ArchiveReceipts`.
- **HTTP**: `ArchiveRoutes`·`ArchiveDtos`·`ArchiveRequestParser`·`ArchiveCursorCodec`, `Main.apiRoutes` 등록.
- **기존 코드 변경**: `MediaReferences.referenced`에 snapshot 참조, `Purpose.allowedActions` ARCHIVE 1~500, PUR-01 `archiveSummary`를 기록 수·최근 제목 3개로 전환.
- 기존 B4 조회 predicate·B7/B8/B9 명령·Worker 경로는 수정하지 않았다. 아카이브 상품이 `lifecycle_status='ARCHIVED'`와 원래 참조를 유지하므로 기존 ACTIVE 조건과 allowedActions가 그대로 차단한다. 이것을 아래 종합 테스트로 고정했다.

## 검증 (실제 PostgreSQL Testcontainers)

| 묶음 | 테스트 | 확인한 통과 조건 |
| --- | --- | --- |
| B10a | `ArchiveCreationTest` 4 | 전체 후보 snapshot·구매 맨앞·순서, token이 page/limit과 무관하고 구매 선택 포함, 다른 page의 편집·후보 추가·이동·목적 편집·구매 변경 409와 전체 무변경, 빈 목적·501개·비후보 구매 거절(500개 허용), PROCESSING job 취소·execution token 해제·FAILED_RETRYABLE, 다른 목적/상품 비영향, custom rename·CAT-06·목적 삭제 뒤 snapshot 불변, snapshot 단독 media 보호, 목록 사진 3·구매 요약·archiveSummary, replay·key 재사용·owner 격리, 복원 뒤에도 생성 key replay |
| B10a | `ArchivedItemGuardTest` 1 | 실제 ARC-02로 만든 ARCHIVED 상품에 ITEM-04/07/08 편집·수동 완료·검토·ITEM-05 삭제·ITEM-06 재분석 409, archived 목적 연결 거절, PUR-08 이동 409/404, PUR-07·PUR-04·PUR-05/06 404, CAT-05 영향 제외·CAT-06 비영향, DUP-01 빈 목록·DUP-02 양방향 404·쌍 행 유지, 취소 job claim Ignored·lease 복구·PENDING 복구 미재활성화, 아카이브 전 판단한 AI 목적 결과가 archived 목적을 연결하지 않음, ITEM-03 allowedActions 빈 목록, category·미지정 목록·홈에서 제외·목적 목록 404, 상품·목적 전체 무변경 |
| B10b | `ArchiveTitleTest` 1 | CAS·같은 제목 no-op·공백/41자 거절·40자 허용·원래 목적 snapshot·목적 row·다른 기록 불변·owner 격리, 복원 시 원래 목적 이름 |
| B10c | `ArchiveRestorationTest` 3 | 전체 ACTIVE 전환(상품당 version +1)·재지정 전환(CAT-06과 같은 값)·살아 있는 category 유지·목적 활동/membership 유지·기록 제거, 취소 job CANCELLED 유지·새 job/outbox 없음·실행 중 Worker 결과 무시·REANALYZE 허용, replay·key 재사용, 재아카이브는 새 기록, 목적 30개 거절과 무변경·한도 해제 뒤 token 변화, category 삭제·제목 수정 뒤 409, 중복 쌍 재노출·stale 쌍 WITHDRAWN·아카이브 중 저장된 상품과 쌍 생성 |
| B10c | `ArchiveDeletionTest` 2 | 상품 DELETED·사진 해제(unreferenced_since)·snapshot 제거로 참조 해제, 목적 DELETED, 다른 상품 불변, 같은 version replay 204·다른 version/owner 404, 복원↔삭제 상호 404 |
| 경합 | `ArchiveConcurrencyTest` 3 | 같은 key 동시 생성 1회+replay, 아카이브 잠금 뒤 대기한 PUR-08 이동 404·snapshot에 미포함, 대기한 Worker finish 무시, 복원·삭제 동시 한쪽만 성공, 제목·복원 동시 한쪽만 성공, 같은 key 동시 복원 1회 |
| HTTP | `ArchiveRoutesTest` 2 | 9개 route의 상태 코드·Location·Idempotency-Replayed·key 순서·query/body 400/422 fields·cursor 결속·signed 사진 URL·archiveSummary·401/404 owner 격리·409 details |
| migration | `DatabaseMigrationTest` +1 | V23 데이터 보존 upgrade, 목적당 하나·owner FK·구매 FK·제목/count 범위·snapshot 중복/카테고리 쌍 제약·cascade·receipt 제약, 전체 버전 목록에 24 |

테스트는 구현 초안 뒤에 작성했다. 그래서 RED를 대신해 핵심 보장 다섯 개를 하나씩 깨뜨린 mutation 확인을 했다(token 검사 제거, job 취소 제거, 복원 중복 재계산 제거, 재지정 제거, snapshot media 참조 제거). 다섯 모두 해당 테스트가 실패했고 원본으로 되돌렸다.

전체 회귀 결과는 아래 "최종 회귀"에 기록한다.

## 독립 리뷰

읽기 전용 subagent가 잠금 순서(Worker claim도 owner 잠금을 먼저 잡음을 확인), token 입력, 취소 job 재활성화 경로, replay, owner 격리, SQL null·순서, media 참조, 계약 일치를 검토했고 정확성 결함은 없었다. Minor 4건 중 2건을 반영했다: ARC-02는 version·빈 목적·500 상한을 후보 행 잠금 **전에** 검사한다(상한 초과 목적이 행 수천 개를 잠그지 않음, owner 잠금이 집합을 고정하므로 결과 동일). ARC-07의 query 거절(400)을 계약에 적었다. 나머지 2건은 그대로 두었다: 아카이브가 `analysis_failure_code`를 명시 저장하는 것(공개 값은 기존 `failRetryableItem`과 같고 REANALYZE가 지움), 제목 수정에서 같은 제목이어도 version 불일치는 409인 것(다른 명령과 같은 순서).

## 판단과 근거

- 확인 token은 B8 영향 token과 같은 형태다. 목적 version·membershipVersion·구매 선택·전체 후보 ID:version이므로 후보 추가/이동/편집/분석 완료와 목적 편집이 모두 무효화한다. 다음 page cursor도 token에 묶었다.
- 분석 중 후보의 상태값은 새 실패 코드 대신 `ANALYSIS_RETRYABLE_FAILURE`를 썼다. C8과 병렬인 클라이언트의 실패 코드 계약을 넓히지 않기 위해서다. 목적 안의 PROCESSING 후보는 재분석으로만 생기므로 이전 이름·카테고리를 이미 가진다.
- 기록 row는 복원·삭제 때 지운다. receipt가 archive FK 없이 결과 body를 가지고 있어 replay에 tombstone이 필요 없다. 목적·상품 row는 기존 receipt FK 때문에 lifecycle 전환만 한다.
- 복원 중복 재계산은 기존 `DuplicateDetector.refresh`를 그대로 썼다. owner·item 잠금 아래에서 실행되고 DECIDED를 바꾸지 않는다.

## 최종 회귀

같은 Podman 명령(`./gradlew test --rerun-tasks`)으로 두 번 실행했다.

- 1차: 683 tests 중 실패 1이었다. `PurposeListAndEditTest`가 B3 시절 계약(archiveSummary.count = ARCHIVED 목적 수, SQL로 lifecycle만 바꿈)을 고정하고 있었다. B10 계약에서 출처가 기록 수로 바뀌었으므로, 테스트가 실제 ARC-02로 기록을 만들고 recentTitles도 확인하도록 고쳤다.
- 2차(리뷰 반영·테스트 수정 뒤 최종 코드): **683 tests 중 681 통과·실패/오류 0·opt-in 2 skip**(PlaywrightRealBrowser·RealUrlPilot), 13분 46초. baseline 666 대비 B10 테스트 17개가 늘었다.

## C11·B11 인계

- **C11:** 종료 확인 화면은 ARC-01 token을 그대로 ARC-02에 보내고, 409 `ARCHIVE_PREVIEW_CONFLICT`면 처음부터 다시 읽는다. 분석 중 후보 수(`analysisInProgressCount`)를 확인창에서 알릴지 정한다. 복원 확인은 `PURPOSE_LIMIT_REACHED`와 재지정 대상 수를 보여 준다. ARC-02/08 응답은 요약이므로 화면은 ARC-04/05를 다시 읽는다. 실패 코드·응답 shape는 계약 문서를 따른다.
- **B11:** 실제 bucket에서 snapshot이 참조하는 사진의 정리 보호, 아카이브 500개 transaction의 실제 DB 시간·잠금 시간, 종단 흐름(저장→…→archive→복원)을 검증한다.
- 미검증: 실제 GCS 객체 삭제(로컬 in-memory 저장소와 참조 SQL로만 확인), 다중 인스턴스 부하 하의 잠금 대기.
