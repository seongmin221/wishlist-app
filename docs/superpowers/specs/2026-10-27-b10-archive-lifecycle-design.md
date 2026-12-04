# B10 아카이브 전체 생명주기 설계

> 2026-10-27 · develop `b795783`(PR #22 C5·#25 C7·#26 B9 병합 포함)에서 시작 · 정책은 [B10 결정](../../history/product-planning/mvp/decisions/b10-archive-lifecycle-policy-2026-10-27.md), 공개 계약은 [아카이브 생명주기 API](../../architecture/server/archive-lifecycle-api.md)

## 의도

목적 하나와 후보 전체를 구매 여부와 무관하게 하나의 종료 기록으로 묶고, 그 기록을 제목만 고치거나, 통째로 되돌리거나, 통째로 지울 수 있게 한다. 기록은 활성 목적·카테고리의 이후 변경과 독립적이어야 하고, 아카이브 중인 원본 상품은 어떤 경로로도 바뀌지 않아야 한다.

**범위:** B10a(ARC-01~05), B10b(ARC-06), B10c(ARC-07~09), V24, OPS-01 사진 참조, PUR-01 archiveSummary 출처 전환, PUR-03 ARCHIVE 허용 조건(1~500), archived 상품에 대한 B7/B8/B9·Worker 차단 종합 검증.

**범위 밖:** 부분 복원·개별 후보 삭제/편집·실행 취소, 구매 단독 확정·웹뷰 결제 자동 구매, archive 검색, 클라이언트 C11, 실제 클라우드·부하 검증(B11). client/와 design/handoff/는 수정하지 않는다.

**anti-goal:** 생성만 만들고 복원/삭제를 미룬 상태를 B10 완료로 보고하는 것. 확인 화면이 읽은 page만 아카이브하는 것. 복원이 취소된 분석을 다시 살리거나, 수정된 기록 제목을 목적 이름으로 되돌리는 것.

## 데이터 모델 (V24)

- `archives` — 기록 header. owner·purpose_id(FK)·title·목적 snapshot(이름·설명·color·icon)·purchased_item_id(FK, nullable)·candidate_count(1~500)·version·archived_at. `unique(purpose_id)`: 목적당 살아 있는 기록 하나. 목록 index `(owner_id, archived_at desc, id desc)`.
- `archive_items` — 후보 snapshot. `(archive_id, position)` PK, `unique(archive_id,item_id)`, 원본 item·media FK(owner 포함), 카테고리 kind/ID/이름/상위. archive 삭제 시 cascade. media 참조 index.
- `archive_receipts` — ARC-02/ARC-08 성공 receipt `(owner, operation, key)`와 결과 body. archive row가 사라져도 replay해야 하므로 archive FK가 없다(owner FK만 있고 목적 열·FK는 없다).
- `archive_deletion_receipts` — ARC-09 `(owner, archive_id)`와 expected_version. B8 `structure_deletion_receipts`와 같은 replay 의미.

기록 row를 복원·삭제 때 지우는 이유: 제품 규칙상 기록이 목록에서 사라지고, 삭제는 사용자가 내용을 없애려는 요청이다. tombstone 없이도 receipt로 replay가 가능하다. 목적·상품 row는 기존 receipt FK 때문에 hard delete하지 않는다([상태 저장](../../architecture/server/wishlist-state-persistence.md)).

상품은 기존 `lifecycle_status='ARCHIVED'`를 쓰고 purpose_id·custom_category_id·media_asset_id를 그대로 유지한다. 그래서 B4 목록·홈·count·duplicate 조회의 ACTIVE predicate는 바꿀 필요가 없다. B4가 우려한 "ARCHIVED 목적에 연결된 ACTIVE 상품"은 목적과 전체 후보를 한 transaction으로 전환하고, AI·편집·이동이 ACTIVE 목적만 연결하므로 생기지 않는다(테스트로 고정).

## 핵심 판단

1. **확인 token은 전체 후보 fingerprint다.** B8 `StructureImpacts`와 같은 형태로 목적 version·membershipVersion·구매 선택·전체 ACTIVE 후보 ID:version을 담는다. 추가/이동은 membershipVersion과 집합을, 편집·분석 완료는 item version을, 목적 편집은 version을 바꾸므로 확인 뒤 모든 변화가 409가 된다. cursor도 token에 묶는다.
2. **분석 중 후보는 job 취소 + FAILED_RETRYABLE.** `transitionAnalysisJob(CANCELLED)`가 execution token·lease를 지우므로 이미 실행 중인 Worker의 claim은 stale이 되고, item은 ARCHIVED라 `canAnalyze`도 거짓이다. 복원 뒤에도 item이 PROCESSING이 아니므로 어떤 Worker·recovery도 그 generation을 다시 반영하지 않는다. 새 실패 코드를 만들지 않고 기존 `ANALYSIS_RETRYABLE_FAILURE`를 써 클라이언트 계약을 넓히지 않는다. PROCESSING 후보는 재분석(ITEM-06)으로만 목적에 남아 있으므로 이전 generation의 이름·카테고리를 이미 가진다. pending metadata는 병합하지 않는다(ITEM-05 취소와 같음).
3. **복원은 snapshot이 아니라 고정된 원본 row를 되살린다.** 아카이브 중 원본은 바뀌지 않으므로 복원 대상은 정확히 snapshot의 item 집합이다. 현재 상태와 달라질 수 있는 외부 참조는 custom category 삭제와 목적 한도뿐이며 ARC-07 token이 이것을 담는다. 재지정 전환 SQL은 CAT-06과 동일하다(`CUSTOM_CATEGORY_DELETED`, CATEGORY override, purpose·review 보존).
4. **중복 쌍은 복원 transaction에서 `DuplicateDetector.refresh`로 재계산한다.** 아카이브 중 상대 상품이 재분석돼 근거가 바뀌었거나 새 상품이 저장됐을 수 있다. refresh는 owner·item 잠금 아래에서 실행되는 기존 함수이며 DECIDED를 바꾸지 않는다. 아카이브·삭제는 쌍 행을 바꾸지 않는다(B9 설계 유지).
5. **사진 참조.** `MediaReferences.referenced`에 `archive_items` 참조를 더한다. 아카이브 중에는 ARCHIVED 상품 참조와 snapshot 참조가 둘 다 보호한다. 기록 삭제는 상품 tombstone 전환(`media_asset_id=null`)·`releaseMedia`·snapshot 제거를 함께 하므로 유예 24시간 뒤 정리된다. 복원은 snapshot만 사라지고 ACTIVE 상품이 계속 참조한다.
6. **잠금·원자성.** 모든 명령은 owner 구조 잠금 → 목적 → 상품(ID 순, `ItemMutationRepository.lockAll`) → 사진 → job 순서다. Worker 반영도 owner 잠금을 먼저 잡으므로 아카이브와 직렬화된다. receipt replay는 잠금 직후 다른 검사보다 먼저 한다.
7. **응답 크기.** ARC-02/08 결과는 receipt에 저장해 replay하므로 서명 URL을 담지 않는 요약만 반환한다. 화면은 ARC-04/05를 다시 읽는다.

## 검증 계획

실제 PostgreSQL(Testcontainers)만 사용한다.

- **B10a** `ArchiveCreationTest`: 전체 후보 snapshot·구매 맨앞·순서·token 페이지 무관, 빈 목적/500 초과/구매 비후보 거절, 확인 뒤 추가·이동·편집·분석 완료·목적 편집 409와 무변경, PROCESSING job 취소·실행 중 Worker 무시, receipt replay·key 재사용, owner 격리, cursor, 활성 category rename/delete·목적 삭제 뒤 snapshot 표시 유지, media 정리 보호.
- **B10b** `ArchiveTitleTest`: CAS·같은 값 no-op·입력 제한·원래 목적/다른 기록 비영향·복원 시 원래 이름.
- **B10c** `ArchiveRestorationTest`·`ArchiveDeletionTest`: 목적 한도 거절·재지정 전환·취소 job 미재활성화·replay·구매 해제·중복 쌍 재노출/재계산·삭제 tombstone·사진 정리·삭제 replay.
- **경합** `ArchiveConcurrencyTest`: 같은 key 동시 생성, 아카이브 vs 후보 이동, 아카이브 vs Worker 완료, 복원 vs 삭제, 제목 vs 복원.
- **종합 차단** `ArchivedItemGuardTest`: 실제 ARC-02로 만든 ARCHIVED 상품에 ITEM-04~08, PUR-04~08, CAT-06, DUP-01/02, Worker finish·maintenance recovery.
- **HTTP** `ArchiveRoutesTest`: 9개 route의 상태 코드·header·query/body 검증·DTO.
- **migration** `DatabaseMigrationTest`: V23 데이터에서 V24 upgrade·제약.
- 전체 `./gradlew test --rerun-tasks` 회귀.

빌더 검토 subagent는 이번 세션에서 생략했다. 사용자 인계 지시가 설계 승인 대기 없이 구현까지 진행하도록 범위를 정했기 때문이다. 리뷰는 구현 뒤 code-review로 대신한다.
