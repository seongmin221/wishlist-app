# B10 아카이브 생명주기 구현 계획

> [설계](../specs/2026-10-27-b10-archive-lifecycle-design.md) · [계약](../../architecture/server/archive-lifecycle-api.md) · 경로의 `app/`는 `server/src/main/kotlin/app/`, 테스트는 `server/src/test/kotlin/app/` 기준

하위 묶음마다 RED(실패 확인) → GREEN → 영향 테스트 → 커밋한다.

## Task 1 — V24와 사진 참조 (B10a 기반)

- `server/src/main/resources/db/migration/V24__archive_lifecycle.sql`: `archives`, `archive_items`, `archive_receipts`, `archive_deletion_receipts`.
- `app/media/MediaReferences.kt`: `archive_items` 참조 추가.
- 테스트: `DatabaseMigrationTest` 버전 목록·V24 upgrade/제약, `MediaCleanupTest`에 snapshot 참조 보존.

## Task 2 — ARC-01/02 (B10a)

- `app/archive/ArchiveModels.kt`(limit·예외·결과), `ArchivePreviews.kt`(후보·token 공용), `ArchivePreviewService.kt`(ARC-01), `ArchiveCreationService.kt`(ARC-02), `ArchiveReceipts.kt`.
- `app/purpose/PurposeModels.kt`: ARCHIVE 허용 1~500.
- 테스트: `archive/ArchiveCreationTest.kt`.

## Task 3 — ARC-03/04/05 조회와 archiveSummary (B10a)

- `app/archive/ArchiveReadService.kt`, `app/purpose/PurposeService.kt`·`PurposeModels.kt`·`app/http/PurposeDtos.kt`(recentTitles).
- 테스트: `archive/ArchiveReadTest.kt`, `purpose/PurposeListAndEditTest` 보강.

## Task 4 — HTTP (B10a~c 공통)

- `app/http/ArchiveRoutes.kt`, `ArchiveDtos.kt`, `ArchiveRequestParser.kt`, `ArchiveCursorCodec.kt`, `Main.kt` 등록, `ApiRouteExposureTest` 목록.
- 테스트: `http/ArchiveRoutesTest.kt`.

## Task 5 — ARC-06 (B10b)

- `app/archive/ArchiveTitleService.kt`. 테스트 `archive/ArchiveTitleTest.kt`.

## Task 6 — ARC-07/08/09 (B10c)

- `app/archive/ArchiveRestorationService.kt`(preview+실행), `ArchiveDeletionService.kt`.
- 테스트: `archive/ArchiveRestorationTest.kt`, `archive/ArchiveDeletionTest.kt`.

## Task 7 — 경합·종합 차단

- 테스트: `archive/ArchiveConcurrencyTest.kt`, `archive/ArchivedItemGuardTest.kt`.

## Task 8 — 회귀·문서

- 전체 `./gradlew test --rerun-tasks`.
- 계약·inventory(ARC 구현 상태·미결정 표)·구현 순서 B10 상태·purpose/media 계약의 B10 문구·구현 이력·INDEX 갱신.
