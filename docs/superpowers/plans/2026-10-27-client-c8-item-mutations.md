# C8 상품 변경 흐름 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** B7 ITEM-04~08·B6 MEDIA-01/02·B3 PUR-01 SELECT를 KMP Fake/Remote로 연결하고, 상품 상세 편집·직접 보완·삭제·재분석·사진 업로드와 C7 연속 처리의 실제 확정·보류·보완 저장을 Android·iOS에 구현한다.

**Architecture:** 기존 SessionLane Presenter·API 단위 routed/gated repository·cache decorator·runtime binding을 확장한다. KMP가 초안·명령 선택·재시도·버전 충돌·변경 전파를 소유하고, 플랫폼은 화면·시트·사진 선택과 JPEG 인코딩만 소유한다.

**Tech Stack:** Kotlin 2.3 KMP(Ktor, kotlinx.serialization, SQLDelight, Koin, SKIE), Compose, SwiftUI(iOS 17).

**Spec:** [C8 설계](../specs/2026-10-27-client-c8-item-mutations-design.md)

## Global Constraints

- API 번호: ITEM-04 편집(PATCH) · ITEM-05 삭제(DELETE) · ITEM-06 재분석(POST analysis-attempts, Idempotency-Key) · ITEM-07 직접 보완(PUT manual-completion) · ITEM-08 검토 결정(PUT review-decision). C7 문서의 다른 번호는 오기다.
- 생략 = 유지, 명시 `null` = 해제. 이름·category는 null 불가. 바뀐 필드만 보낸다(ITEM-07 name·categoryId는 항상).
- 오류 code는 서버 문자열 그대로: `WISHLIST_ITEM_VERSION_CONFLICT`·`WISHLIST_ITEM_STATE_CONFLICT`(둘 다 `details.currentVersion`), `CATEGORY_NOT_AVAILABLE`·`PURPOSE_NOT_AVAILABLE`·`MEDIA_NOT_AVAILABLE`, `INVALID_WISHLIST_ITEM_INPUT`(+fields), `WISHLIST_ITEM_NOT_FOUND`, `WISHLIST_ITEM_REANALYSIS_RATE_LIMITED`(429 Retry-After), `IDEMPOTENCY_KEY_REUSED`, MEDIA 코드는 [B6 계약](../../architecture/server/media-upload-api.md#오류).
- `ErrorKind`에 값을 추가하지 않는다(Swift exhaustive switch). 410 → `CONFLICT`(code 유지), 503의 `Retry-After`도 읽는다, `details.reason` → `ClientError.reason: String? = null`(맨 끝 인자, Swift 테스트 생성자 호출 갱신).
- 갱신은 진입·foreground·사용자 새로고침·**사용자 변경 결과 전파**뿐. polling·timer 조회 금지.
- C5 사진 handoff(URL 결합)·C7 window/anchor·연속 처리 큐 규칙을 깨지 않는다. 기존 테스트는 계속 통과해야 한다.
- DEBUG: ITEM-04~08·MEDIA-01/02 FAKE. RELEASE: 모두 UNAVAILABLE. REMOTE는 MockEngine 테스트에서만.
- 서버 디렉터리·다른 worktree는 수정하지 않는다. 공용 docs INDEX는 C8 줄만 최소로 더한다.
- 커밋: `feature(kmp|android|ios): 한글 설명` 또는 `docs:`/`bugfix:` + 빈 줄 + 짧은 본문 + `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. issue 번호 없음.
- 빌드(저장소 루트): `JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ANDROID_HOME=$HOME/Library/Android/sdk ./client/gradlew -p client -Dorg.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home <tasks>`.
- iOS 시뮬레이터는 C8 전용 복제 기기(`C8 iPhone 17 Pro`)를 쓴다. 이미 부팅된 다른 기기·에뮬레이터(`emulator-5554`)는 다른 세션 소유일 수 있으니 건드리지 않는다. Android 확인은 `Pixel_5_API_30`을 `-port 5580`으로 띄운다.

## Review Focus

1. 편집 저장 409 VERSION → ITEM-03 재조회, 바뀐 칸만 초안 유지·안내, 다시 저장은 새 version. (Task 3 `editConflictRebasesDraft`)
2. 확정 던지기 실패 → 카드가 큐 맨 앞으로 돌아오고 `confirmed` 수는 그대로, 409면 재조회 후 이미 처리됐으면 조용히 빠짐. (Task 4 `confirmFailureReturnsCard`, `confirmConflictAlreadyDoneDrops`)
3. 재분석 NETWORK 실패 후 재시도 → 같은 Idempotency-Key, 성공 뒤 새 동작은 새 key. (Task 3 `reanalyzeRetryReusesKey`)
4. 계정 전환 중 늦은 ITEM-04/MEDIA 응답 → 게시·캐시·변경 알림 없음, 업로드 취소. (Task 1 `staleSessionMutationNotPublished`, Task 3 `staleSessionSaveDropped`)
5. 사진 JPEG 정리 → EXIF(APP1)·MPF·COM·EOI 뒤 byte 제거, 치수는 SOF, 5MiB·2048 초과·progressive 외 SOF 거절. (Task 2 `JpegPhotoTest`)
6. 삭제 확인 → `deletionImpact` 없으면 ITEM-03 먼저, 성공·이미 삭제(204)면 닫힘·목록에서 제거. (Task 3 `deleteLoadsImpactThenRemoves`)

---

### Task 1: 상품 변경 계약 (ITEM-04~08, PUR-01 SELECT, 변경 전파)

**Files (shared, commonMain 기준 `client/shared/src/commonMain/kotlin/app/wishlist/shared/`):**
- Modify: `model/WishlistItem.kt`(`ProductSnapshot.imageMediaId`, `imageKey`, `WishlistItem.deletionImpact`), `model/PurposeCatalog.kt`(`PurposeOption`)
- Create: `model/ItemCommands.kt`(`Change`, `ItemEdit`, `ManualCompletion`, `ReviewDecision`, `ReviewCommand`, `DeletionImpact`, `PurposeImpact`)
- Create: `repository/ItemMutationRepository.kt`; Modify `repository/PurposeRepository.kt`(`options()`)
- Modify: `data/remote/ItemDtos.kt`, `ItemMapper.kt`(imageMediaId·deletionImpact), `ApiErrorMapper.kt`(410·503 Retry-After·reason·currentVersion 주석), `core/ClientError.kt`(`reason`)
- Create: `data/remote/RemoteItemMutationRepository.kt`, `data/remote/ItemMutationBodies.kt`; Modify `RemotePurposeRepository.kt`, `PurposeMapper.kt`(SELECT)
- Modify: `data/fake/FakeStore.kt`(wire 규칙), `FakeControls.kt`(기존 dev 제어를 새 규칙 위에), Create `data/fake/FakeItemMutationRepository.kt`; Modify `FakePurposeRepository.kt`
- Create: `data/local/CachedItemMutationRepository.kt`(캐시 upsert/remove + `ItemChanges` 발행), `core/ItemChanges.kt`(internal bus)
- Modify: `di/RepositoryBindings.kt`(FAKE/REMOTE 구현 집합), `di/RuntimeFacades.kt`(Routed/Gated/Unavailable), `di/SharedModules.kt`, `di/SharedRuntime.kt`(`itemMutationRepository()`), Android/iOS 앱 바인딩(`AppRuntimeConfig`)의 DEBUG ITEM-04~08 FAKE
- Test: `commonTest/.../repository/ItemMutationContractTest.kt`(Fake·MockEngine 같은 시나리오), `data/remote/ScriptedItemMutationServer.kt`, `data/remote/ItemMapperTest.kt`, `ApiErrorMapperTest.kt`, `data/local/CachedItemMutationRepositoryTest.kt`, 기존 `FakeItemStateTransitionTest`·`SharedModulesTest`·`RuntimeDebugControlsTest` 갱신, PUR SELECT 계약

**Interfaces — Produces:**
```kotlin
sealed interface Change<out T> { data object Keep : Change<Nothing>; data class Set<T>(val value: T) : Change<T>; data object Clear : Change<Nothing> }
data class ItemEdit(val name: Change<String> = Keep, val brand: Change<String> = Keep, val categoryId: Change<String> = Keep, val purposeId: Change<String> = Keep, val mediaId: Change<String> = Keep) { val isEmpty }
data class ManualCompletion(val name: String, val categoryId: String, val brand: Change<String> = Keep, val purposeId: Change<String> = Keep, val mediaId: Change<String> = Keep)
enum class ReviewDecision { CONFIRM, DEFER }
data class ReviewCommand(val decision: ReviewDecision, val categoryId: Change<String> = Keep, val purposeId: Change<String> = Keep)
data class DeletionImpact(val purpose: PurposeImpact?); data class PurposeImpact(val id: String, val name: String, val candidateCount: Int, val remainingCount: Int)
data class PurposeOption(val id: String, val name: String, val colorKey: String, val iconKey: String, val version: Int) // keys: UI 소문자 token(PurposeStyleKeys.fromWire)
interface ItemMutationRepository {
    suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit): ClientResult<WishlistItem>          // ITEM-04
    suspend fun delete(id: String): ClientResult<Unit>                                                      // ITEM-05
    suspend fun reanalyze(id: String, idempotencyKey: String): ClientResult<WishlistItem>                   // ITEM-06
    suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion): ClientResult<WishlistItem> // ITEM-07
    suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand): ClientResult<WishlistItem>          // ITEM-08
}
internal interface SnapshotItemMutationRepository : ItemMutationRepository { /* 같은 5개 + expected: SessionSnapshot */ }
PurposeRepository.options(): ClientResult<List<PurposeOption>>   // PUR-01 projection=SELECT, limit 30, cursor 이어 읽기
internal sealed interface ItemChange { val snapshot: SessionSnapshot; data class Updated(item); data class Deleted(id) }
internal class ItemChanges { val events: SharedFlow<ItemChange>; fun emit(change) }
```

**Fake 규칙(서버 B7과 같게):** 처리 순서는 계약 오류 표 순서(id 형식 400 → body 422 → 404 → VERSION 409 → STATE 409 → 텍스트 422 → 참조 409(category → purpose → media) → 429). ITEM-04 빈 edit은 422(빈 fields). 실제 변경이 없으면 version 그대로 현재 표현. 바뀐 값은 USER, 목적 `Clear`는 `ItemPurpose(id=null, source=USER)`(같은 null이라도 UNASSIGNED/AI에서면 변경). 브랜드 `Clear`는 null. category/purpose를 바꾼 뒤 PENDING/DEFERRED이고 AI category·AI 목적이 하나도 없으면 CONFIRMED. ITEM-07 허용: ACTIVE + PARTIAL/FAILED_RETRYABLE/FAILED_TERMINAL + 수동 미완료 → 이름·category USER(같은 값도), `manualCompletionAt=now`, CONFIRMED, 분석 상태 유지. ITEM-08 허용: ACTIVE + READY + 이름·category + PENDING + 수동 미완료. ITEM-05: ACTIVE(PROCESSING 포함) → DELETED(진행 분석 무시), 이미 DELETED는 성공, ARCHIVED는 STATE 409. ITEM-06: key UUID 검사 → replay 우선(같은 key·같은 상품은 현재 상품 성공, 다른 상품 `IDEMPOTENCY_KEY_REUSED`, 삭제된 대상 404) → ACTIVE + FAILED_RETRYABLE + 수동 미완료 → PROCESSING·새 generation, owner 60초 10건 초과 429(retryAfter). 단일 상품 응답(ITEM-03·04·06·07·08)은 `deletionImpact`를 채운다(목적 ACTIVE 후보 수). Fake 오류의 `ClientError.code`·`currentVersion`·`fields`는 서버 문자열 그대로.

**Remote:** `AuthenticatedTransport`로 snapshot을 넘겨 보내기 전 비교. body는 `JsonObject`로 직접 만든다(Keep 생략, Clear는 JsonNull). ITEM-05 204, ITEM-06 200 + `Idempotency-Replayed` 무시. PUR-01 SELECT는 `?projection=SELECT&limit=30`(+cursor) 응답 `{purposes:[{id,name,colorKey,iconKey,version}], nextCursor}` — 실제 키는 서버 `PurposeDtos.kt`·계약 문서로 확인.

**캐시·전파:** `CachedItemMutationRepository`는 성공 결과를 `LocalStore.upsertItem(snapshot, item)`, 삭제는 `removeCachedItem(snapshot, id, Int.MAX_VALUE)`, 그 뒤 `ItemChanges.emit`. 모두 그 snapshot의 `withCurrent` 안에서.

- [ ] 실패하는 계약 테스트(Fake·MockEngine 공통 시나리오: 각 명령 성공·필드 생략/Clear·무변경 version 유지·자동 확정·상태 409·VERSION 409 currentVersion·422 fields·404·재분석 replay/재사용 key/429·삭제 반복·deletionImpact·SELECT·stale session) 작성
- [ ] 모델·명령·DTO·mapper·오류 mapper
- [ ] Fake·Remote·Scripted server·cache·ItemChanges·binding
- [ ] `:shared:allTests` 통과, 커밋 `feature(kmp): 상품 변경 명령 계약 연결`

### Task 2: 사진 정리·업로드 (MEDIA-01/02)

**Files:**
- Create: `domain/JpegPhoto.kt`(`PreparedPhoto(bytes, width, height)`, `JpegPhoto.prepare(bytes): ClientResult<PreparedPhoto>` — VALIDATION code `PHOTO_TOO_LARGE`/`PHOTO_DIMENSIONS_EXCEEDED`/`PHOTO_UNSUPPORTED`)
- Create: `model/Media.kt`(`MediaStatus`, `MediaUploadTarget(url, headers, expiresAt)`, `MediaAsset(id, status, byteSize, width, height, upload, displayUrl)`), `repository/MediaRepository.kt`(`createUploadIntent(spec: MediaUploadSpec, idempotencyKey)`, `complete(mediaId)`, `MediaObjectStore.put(target, bytes)`)
- Create: `data/remote/RemoteMediaRepository.kt`, `RemoteMediaObjectStore.kt`(인증 없는 별도 Ktor client, `ByteArrayContent(bytes, image/jpeg)` + 나머지 headers 그대로), `data/fake/FakeMedia.kt`(FakeStore 안 owner별 media: PENDING 15분·owner 10개·receipt replay·PUT 저장·completion 검사·READY display URL `https://media.wishlist.invalid/display/{id}`), `domain/PhotoUploader.kt`(internal)
- Modify: FakeStore ITEM-04/07 `mediaId`(owner READY·다른 상품 미사용, 아니면 `MEDIA_NOT_AVAILABLE`; 연결 시 imageUrl=display·imageMediaId·imageSource USER; Clear → 분석 이미지(Entry에 보관)·AI 또는 null), Remote Scripted server, binding(MEDIA-01/02), `DebugControls.fakeMediaBytes(url): ByteArray?`
- Test: `domain/JpegPhotoTest.kt`(직접 만든 JPEG byte fixture: APP1·MPF APP2·COM·EOI 뒤 byte 제거, ICC APP2 유지, SOF3 거절, 16bit 거절, 2049px 거절, 치수 읽기), `repository/MediaContractTest.kt`(Fake·MockEngine: 201/200 replay, READY replay upload null, 410, 422 reason, 409 object missing, 503 same key, 429), `domain/PhotoUploaderTest.kt`(재시도 규칙·취소·stale session)

**Interfaces — Produces:**
```kotlin
internal class PhotoUploader(media: MediaRepository, store: MediaObjectStore, ids: IdGenerator, delay: suspend (Long) -> Unit) {
    suspend fun upload(photo: PreparedPhoto): ClientResult<MediaAsset>   // READY asset
}
```
재시도: MEDIA-01 503 `MEDIA_STORAGE_UNAVAILABLE` 같은 key 최대 2회(1s·2s), 410/422 `MEDIA_INVALID_IMAGE` 새 key로 처음부터 1회, PUT 실패(NETWORK·5xx) 최대 2회, completion 409 `MEDIA_OBJECT_MISSING` → PUT 후 1회, 503 `MEDIA_BUSY` Retry-After(기본 1s) 최대 2회, 429·그 밖은 그대로 실패. 취소는 전파.

- [ ] 실패하는 테스트 → 구현 → `:shared:allTests` → 커밋 `feature(kmp): 사진 정리와 업로드 계약`

### Task 3: 상품 상세 편집 Presenter

**Files:**
- Create: `domain/ItemDraft.kt`(`ItemDraft`, `PhotoDraft`, `DraftField`, `ItemDraftRules`), `presentation/PurposePickerPresenter.kt`, `presentation/PhotoBytes.kt`(+ `iosMain` `NSData` → `PhotoBytes` helper)
- Modify: `presentation/ItemDetailState.kt`, `presentation/ItemDetailPresenter.kt`(SessionLane 규칙 유지), `di/SharedRuntime.kt`(`itemDetailPresenter()` 의존성, `purposePickerPresenter()`)
- Modify: `presentation/CategoryListPresenter.kt`, `PurposeDetailPresenter.kt`, `HomePresenter.kt`, `PurposeHomePresenter.kt`(ItemChanges 소비)
- Test: `presentation/ItemDetailPresenterTest.kt`(확장), `domain/ItemDraftRulesTest.kt`, `presentation/PurposePickerPresenterTest.kt`, 목록·홈 전파 테스트

**Interfaces — Produces:**
```kotlin
data class ItemDraft(val name: String, val brand: String, val category: CategoryRef?, val purpose: PurposeRef?, val photo: PhotoDraft)
data class CategoryRef(val id: String, val name: String?); data class PurposeRef(val id: String, val name: String?, val colorKey: String?, val iconKey: String?)
sealed interface PhotoDraft { Keep; Removed; data class Picked(val token: Long, val status: PhotoUploadStatus, val mediaId: String?, val error: ClientError?) }
enum class PhotoUploadStatus { PREPARING, UPLOADING, READY, FAILED }
enum class DraftField { NAME, BRAND, CATEGORY, PHOTO }
object ItemDraftRules {
    fun from(item: WishlistItem): ItemDraft
    fun changedFields(item, draft): Set<DraftField>
    fun invalidFields(item, draft, completing: Boolean): Set<DraftField>   // 바뀐 이름·브랜드만 길이·한 줄 검사, completing이면 이름·category 필수
    fun usesManualCompletion(item): Boolean   // MANUAL_COMPLETE ∈ allowedActions && DetailKinds.of(item).kind == INCOMPLETE
    fun rebase(original: WishlistItem, latest: WishlistItem, draft: ItemDraft): ItemDraft  // 사용자가 바꾼 칸만 유지
}
data class ItemDetailState(item, loading, error,
    val draft: ItemDraft? = null, val fieldErrors: Set<DraftField> = emptySet(), val saving: Boolean = false,
    val notice: DetailNoticeKind? = null,   // SAVE_FAILED, CHANGED_ELSEWHERE, PHOTO_FAILED, REANALYZE_LIMITED, ACTION_FAILED
    val noticeError: ClientError? = null,
    val delete: DeleteConfirmState? = null, // loading impact / impact / deleting
    val deleted: Boolean = false, val reanalyzing: Boolean = false)
ItemDetailPresenter intents: startEdit(), setName(String), setBrand(String), setCategory(id, name), setPurpose(PurposeRef?), pickPhoto(PhotoBytes), retryPhoto(), revertPhoto(), removePhoto(), cancelEdit(): Boolean(dirty면 false → 플랫폼 확인창), discardEdit(), save(), requestDelete(), confirmDelete(), dismissDelete(), reanalyze(), consumeNotice()
PurposePickerPresenter: open(selectedId), select(id) → result, clear() → result(null), onCreated(PurposeDetail), retry(); state(options, selectedId, loading, error, result)
```
규칙: save는 `ItemDraftRules.usesManualCompletion`이면 ITEM-07, 아니면 바뀐 필드만 ITEM-04(바뀐 것이 없으면 요청 없이 편집 종료). 사진이 PREPARING/UPLOADING이면 끝날 때까지 기다린 뒤 저장, FAILED면 저장하지 않고 PHOTO_FAILED. 409 VERSION/STATE → ITEM-03 재조회 → `rebase` → CHANGED_ELSEWHERE(STATE면 편집 불가 상태가 될 수 있음: EDIT 미허용이면 초안 버리고 안내). 참조 409 → 해당 칸 오류. 422 fields → fieldErrors. 재분석 key는 동작마다 새로, NETWORK/TIMEOUT/SERVER 실패 뒤 `reanalyze()`는 같은 key 재사용, 성공·확정 실패 뒤 버림. 삭제는 `deletionImpact`가 없으면 ITEM-03 먼저. 계정 변경 → Initial(기존 C4 규칙), 업로드·명령 취소.

- [ ] 실패하는 테스트 → 구현 → `:shared:allTests` → 커밋 `feature(kmp): 상품 편집·삭제·재분석 Presenter`

### Task 4: 연속 처리 확정·보류·보완 저장

**Files:** Modify `presentation/HomeFlowState.kt`, `presentation/HomeFlowPresenter.kt`, `di/SharedRuntime.kt`(`homeFlowPresenter()`에 mutation·media·get 주입); Test `presentation/HomeFlowPresenterTest.kt`

**Interfaces — Produces:**
```kotlin
data class HomeFlowCard(val item: WishlistItem, val anchorCursor: String?, val draft: FlowCardDraft = FlowCardDraft())
data class FlowCardDraft(val category: Change<CategoryRef> = Keep, val purpose: Change<PurposeRef> = Keep)   // 리뷰 카드 초안
HomeFlowState += confirmed: Int, deferred: Int, saved: Int, reanalyzed: Int, skipped: Int,
                 fill: ItemDraft? (현재 보완 카드 초안), fieldErrors, saving: Boolean, notice: FlowNotice?(SAVE_FAILED, CHANGED_ELSEWHERE, PHOTO_FAILED, REANALYZE_LIMITED)
intents: confirm(), defer()  // review: 낙관 — 카드 즉시 제거, ITEM-08(expectedVersion=item.version, 초안 category/purpose), 실패 시 맨 앞 복귀
         changeCategory(id, name), changePurpose(PurposeRef?)   // 현재 리뷰 카드 초안
         skip()  // = 기존 pass()(review에서는 쓰지 않음; pass는 skip 별칭으로 유지)
         setFillName, setFillCategory, pickFillPhoto, retryFillPhoto, revertFillPhoto, saveFill(), reanalyze()
         consumeNotice()
```
규칙: 실패 복귀 카드는 `position/total`에 다시 포함, 409는 ITEM-03 재조회 후 `requiredAction == CLASSIFICATION_REVIEW`(fill은 정보 보완 그룹)이면 최신 item + 기존 초안으로 복귀, 아니면 조용히 제거. NOT_FOUND는 제거. 동시에 여러 확정이 진행될 수 있다(다른 상품). 복귀는 진행 중 던지기와 겹치지 않게 큐 맨 앞에 넣고 상태를 한 번 게시한다. foreground window 재구성은 저장 중인 ID를 큐에 다시 넣지 않는다(성공 대기 ID 집합). 보완 저장은 기다림(saving), 성공 → saved++ 다음, 실패 → 유지·오류. 재분석 성공 → reanalyzed++ 다음. 요약은 review `confirmed/deferred`, fill `saved/skipped/reanalyzed`. 성공 결과는 cache decorator를 거쳐 ItemChanges로 홈에도 전파.

- [ ] 실패하는 테스트(Review Focus 2 포함) → 구현 → `:shared:allTests` → 커밋 `feature(kmp): 연속 처리 확정·보류·보완 저장`

### Task 5: Android 화면

**Files:** `client/android/src/main/kotlin/app/wishlist/android/feature/detail/*`(편집·보완·메뉴·삭제·사진), 새 `feature/edit/`(PurposeSheet, PhotoPicker+`JpegEncoder`, DeleteConfirm, DiscardConfirm), `feature/flow/*`(확정·보류·보완 저장·변경 시트), `src/debug/.../DebugSeedImages.kt`(`media.wishlist.invalid` → `DebugControls.fakeMediaBytes`), `ProductPhoto.kt`(cacheKey = `imageKey`), 새 `res/values/edit_strings.xml`(기존 strings.xml 최소 변경), 테스트 `src/test/...`(인코더 치수·회전·품질 루프, 순수 함수)

- [ ] 보드 FProductDetail/Edit/Fill/FillEdit/PurposeSheet/DeleteConfirm/Processing, FHomeReviewFlow/FHomeFillFlow L·D와 `screens.md`·`motion.md` 확인
- [ ] 구현 → `:android:testDebugUnitTest :android:assembleDebug :android:assembleRelease :android:lintDebug` → 에뮬레이터 L/D 스크린샷(`docs/history/architecture/client/c8-shots/android/`) → 커밋 `feature(android): 상품 편집·보완·삭제·사진과 연속 처리 저장`

### Task 6: iOS 화면

**Files:** `client/ios/Wishlist/Features/Detail/*`, 새 `Features/Edit/`(PurposeSheet, PhotoPicker+`JpegEncoder`, DeleteConfirm), `Features/Flow/*`, `Debug/SeedImageProtocol.swift`(media host), `ProductPhoto.swift`(cache key), `Localizable.xcstrings`, `project.pbxproj`, `WishlistTests/*`

- [ ] 같은 보드 확인 → 구현 → `xcodebuild test`(C8 전용 시뮬레이터)·Release simulator build → L/D 스크린샷(`c8-shots/ios/`) → 커밋 `feature(ios): 상품 편집·보완·삭제·사진과 연속 처리 저장`

### Task 7: 전체 검증과 문서

- [ ] `:shared:allTests :shared:linkReleaseFrameworkIosArm64`, Android unit/assemble/lint, iOS test/Release build, `gen_tokens.py --check`, `git diff --check`
- [ ] 409·저장 실패·오프라인(NETWORK)·업로드 실패 경로를 DEBUG `failNext`로 두 플랫폼에서 확인
- [ ] `docs/architecture/client/{kmp,server-integration-status,android,ios}.md`, `docs/history/architecture/client/c8-item-mutations-implementation-2026-10-27.md`, 필요 Q&A, INDEX 갱신 → 커밋 `docs: C8 상품 변경 흐름 구현 기록`
