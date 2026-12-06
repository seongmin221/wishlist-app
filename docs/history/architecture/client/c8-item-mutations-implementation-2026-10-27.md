# C8 상품 변경 흐름 구현 기록 (2026-10-27)

시작 브랜치 `client/c8-item-mutations`, develop `b795783`(C5 PR B #22, C7 #25, B9 #26 병합 후). 서버 B10(`server/b10-archive-lifecycle`)은 별도 세션이며 서버 파일은 참고만 했고 변경하지 않았다.

[설계](../../../superpowers/specs/2026-10-27-client-c8-item-mutations-design.md) · [계획](../../../superpowers/plans/2026-10-27-client-c8-item-mutations.md) · [B7 변경 계약](../../../architecture/server/wishlist-item-mutation-api.md) · [B6 사진 계약](../../../architecture/server/media-upload-api.md) · [화면](c8-shots/INDEX.md).

## 범위

- **ITEM-04~08:** 편집, 삭제, 재분석, 직접 보완, 검토 결정을 Fake·Remote·MockEngine·캐시 decorator로 구현했다. DEBUG FAKE / RELEASE UNAVAILABLE이다.
- **MEDIA-01/02:** 사진 업로드 의도, signed PUT, 완료 확인을 같은 방식으로 구현했다.
- **PUR-01 SELECT:** 목적 시트용 목록(limit 30, cursor 이어 읽기)을 구현했다.
- **상품 상세:** ⋯ 메뉴(편집·삭제), 그 자리 편집, 정보 보완 보기·편집, 변경 버리기 확인, 삭제 확인(목적 영향·도움말), 목적 시트, 카테고리 시트 재사용, 사진 선택·인코딩·업로드 상태, 409 안내.
- **연속 처리:** 분류·목적 확인의 확정·보류 실제 저장과 카드 `변경`, 정보 보완의 `저장하고 다음`·`다시 분석하기`·사진·이름·카테고리 입력. C7의 임시 넘김과 안내 줄을 걷어 냈다.
- **변경 전파:** 저장 결과를 같은 runtime의 `ItemChanges`로 카테고리 목록·목적 상세·목적 탭·홈에 전달한다.
- **범위 밖:** C9 이동·카테고리/목적 삭제, C10 중복 비교, C11 archive, 실제 Firebase 연결("인증 연결" 단계), 서버 변경.

## API 번호 정정

C7 설계·기록이 ITEM 번호를 섞어 적었다(예: "ITEM-07 검토", "ITEM-05 정보 보완 저장"). 서버 계약 기준 번호는 다음과 같고, C8 문서·코드는 이 번호를 쓴다. C7 문서는 고치지 않고 이 기록으로 정정한다.

| 번호 | 동작 | wire |
| --- | --- | --- |
| ITEM-04 | 편집 | PATCH, 바뀐 필드만, `expectedVersion` |
| ITEM-05 | 삭제 | DELETE, 204(이미 삭제도 204), version 없음 |
| ITEM-06 | 재분석 | POST `analysis-attempts`, `Idempotency-Key` |
| ITEM-07 | 직접 보완 | PUT `manual-completion`, 이름·category 필수 |
| ITEM-08 | 검토 결정 | PUT `review-decision` |

## 사용자 답변 (2026-10-27)

1. **분류·목적 확인 카드의 `변경`은 카드 초안이다.** 카테고리·목적을 바꾸면 카드 표시만 바뀌고, 확정·보류 때 ITEM-08 body에 `categoryId`·`purposeId`를 함께 보낸다(목적 해제는 `purposeId: null`). 즉시 ITEM-04로 저장하지 않는다.
2. **던지기 저장 실패는 카드 복귀다.** 확정·보류는 모션과 함께 바로 다음 카드로 넘어가고 저장은 뒤에서 진행한다. 실패하면 그 카드를 큐 맨 앞에 다시 올리고 짧은 안내를 보인다. 요약 `확정 n · 보류 n`은 성공만 센다. 409면 ITEM-03을 다시 읽어 아직 검토 대상이면 최신 값으로 다시 보이고(초안 유지), 이미 처리됐으면 조용히 뺀다.
3. **편집 409는 최신 값 위에 내 수정을 유지한다.** 최신 상품을 다시 읽고 사용자가 바꾼 칸만 초안으로 남긴 채 "다른 곳에서 바뀐 내용을 불러왔어요. 확인한 뒤 다시 저장해 주세요"를 보인다. 저장을 다시 누르면 새 version으로 보낸다.
4. **`고른 사진 빼기`를 둔다.** 사용자 사진(이미지 출처 USER)이 있을 때만 `사진 변경`이 선택지(사진 보관함에서 고르기 / 고른 사진 빼기)를 연다. 빼기는 `mediaId: null`이며 저장 뒤 분석 이미지로 돌아가거나 이미지 없음이 된다.

## KMP 설계

- **명령 값:** `Change<T>`(`Keep`/`Set`/`Clear`)로 "보내지 않음·값·null"을 구분한다. `ItemEdit(name, brand, categoryId, purposeId, mediaId)`, `ManualCompletion`, `ReviewCommand(decision, categoryId, purposeId)`. 이름·category 비우기는 `require`로 막는다(공개 값이라 Swift에서도 보인다).
- **저장소:** `ItemMutationRepository`(edit·delete·reanalyze·completeManually·decideReview)와 Kotlin-internal `SnapshotItemMutationRepository`(요청 시점 `SessionSnapshot` 포함). API별 routed·gated·unavailable facade를 두고, `CachedItemMutationRepository`가 성공 결과를 캐시에 upsert(삭제는 제거)한 뒤 `ItemChanges`에 발행한다. facade 체인은 Gated → Cached → Routed다.
- **ItemChanges:** `ItemChange.Updated(item)`/`Deleted(id)`를 세션 snapshot과 함께 보내는 `SharedFlow`(replay 없음, 버퍼 64, 오래된 것 버림, `tryEmit`). 소비자는 이벤트를 힌트로만 쓴다. 카테고리 목록·목적 상세는 메모리 window에서 카드를 교체·제거하고(범위 밖은 제거, 안으로 들어오면 정렬 위치가 현재 window 안일 때만 삽입), 목적 머리·홈 요약·목적 탭은 알림 묶음마다 한 번 다시 읽는다. polling은 없다.
- **필드 생략과 null:** 저장값과 같은 필드는 보내지 않는다(긴 추출명도 그대로 저장 가능). 브랜드 비우기는 `null`. ITEM-07만 이름·category를 같은 값이어도 보낸다.
- **version과 409:** 화면의 `item.version`을 `expectedVersion`으로 보낸다. VERSION/STATE 409는 `currentVersion`을 담고, Presenter가 ITEM-03을 다시 읽어 `ItemDraftRules.rebase`로 사용자가 바꾼 칸만 최신 값 위에 남긴다. 더는 편집할 수 없으면 초안을 버리고 `SAVE_FAILED`다.
- **멱등 key:** ITEM-06은 사용자 한 번의 동작마다 새 UUID, NETWORK·TIMEOUT·SERVER 뒤 같은 동작의 재시도는 같은 key, 성공이나 그 밖의 실패는 key를 버린다. 429는 `REANALYZE_LIMITED`(`Retry-After` 초 안내)이다. replay 200도 성공이다. MEDIA-01도 key를 쓴다.
- **세션 snapshot 게이트:** 모든 명령은 요청 시점 snapshot으로 보낸다(Remote transport가 보내기 전·token 뒤 비교, Fake는 snapshot 비교). 결과는 그 snapshot의 `withCurrent` 안에서만 게시한다. 계정이 바뀌면 초안·업로드·명령을 버리고 화면은 C4처럼 닫힌다. 캐시 쓰기는 `SqlLocalStore`가 같은 mutex로 게이트하므로 `withCurrent` 안에 중첩하지 않는다(교착 방지).
- **ItemDraft:** `ItemDraftRules`가 dirty 판정(공백만은 빈 값, category·purpose는 id 비교)·바뀐 텍스트만 검사(1~200 code point, 한 줄)·명령 선택(`MANUAL_COMPLETE` 허용 + 정보 보완이면 ITEM-07, 아니면 ITEM-04)·409 rebase를 한 곳에서 맡는다. Fake의 텍스트 검사도 같은 규칙을 호출한다.
- **MEDIA-01/02와 PhotoUploader:** MEDIA-01(`byteSize`·`width`·`height` = 정리한 byte) → signed PUT(받은 headers 그대로, 인증 헤더 없음, 별도 HttpClient·120초 timeout) → MEDIA-02 → ITEM-04/07에 `mediaId`. 재시도 규칙은 다음과 같다.
  - MEDIA-01 503 `MEDIA_STORAGE_UNAVAILABLE`: 같은 key, 최대 2회(1초·2초).
  - 410 `MEDIA_UPLOAD_EXPIRED`·422 `MEDIA_INVALID_IMAGE`: 새 key로 처음부터 한 번.
  - PUT의 NETWORK·SERVER 실패: 최대 2회. **PUT 412는 "이미 올라감"으로 받아들인다**([QA-CLI-021](../../../learning/client/q-and-a/QA-CLI-021-signed-put-412-is-uploaded.md)). 객체는 media마다 한 번만 쓰이고 MEDIA-02가 객체를 검증하므로 안전하다.
  - completion 409 `MEDIA_OBJECT_MISSING`: PUT을 다시 한 뒤 completion 한 번 더.
  - 503 `MEDIA_BUSY`: `Retry-After`를 1~10초로 제한해 기다리고 최대 2회(상한 없는 대기를 막는 보완).
  - 429와 그 밖의 오류, `SESSION_CHANGED`는 그대로 실패한다. 매 PUT 직전에 현재 세션이 요청 snapshot과 같은지 다시 확인한다.
- **JpegPhoto 규칙:** 플랫폼이 회전을 픽셀에 적용해 긴 변 ≤ 2048로 만든 JPEG를 넘기면, `JpegPhoto.prepare`가 APP0(plain JFIF)·APP2(ICC)·APP14(Adobe 12 byte) 외 segment·COM·첫 EOI 뒤 byte를 지우고(MPF 보조 이미지·HDR gain map 포함) 서버 `JpegInspector`와 같은 규칙(SOF0/1/2 하나, 8bit, component 1·3, SOS ≤ 64, 1~5,242,880 byte, 변 ≤ 2048)으로 검사한다. 치수는 SOF에서 읽는다. 실패는 `PHOTO_UNSUPPORTED`·`PHOTO_TOO_LARGE`·`PHOTO_DIMENSIONS_EXCEEDED`(VALIDATION)다. 5 MiB 한도는 정리한 뒤 byte에 적용한다.
- **`PhotoBytes`:** 플랫폼이 고른 사진을 JPEG byte로 넘기는 공개 값. 생성 시 복사하며 iOS는 `photoBytes(data: NSData)` helper가 한 번의 memcpy로 만든다.
- **localdb v4:** `item_cache`에 `product_image_media_id` 열을 더했다(`3.sqm`). 캐시된 사용자 사진 상품도 `imageKey = media:{id}`를 유지한다.
- **표시 URL과 imageKey:** `ProductSnapshot.imageKey`는 `imageMediaId`가 있으면 `media:{id}`, 없으면 `imageUrl`이다. `imageMediaId`가 있는데 URL이 없으면 placeholder를 보이고 다음 조회에서 얻는다.
- **ErrorKind 불변:** 새 값을 만들지 않았다. 410은 CONFLICT로 매핑하고 code를 보존한다. `Retry-After`는 429에 더해 503에서도 읽고 `details.reason`을 `ClientError.reason`에 넣는다.
- **ItemDetailPresenter 확장:** 편집 초안·저장·409 rebase·삭제 확인(`deletionImpact`가 없으면 ITEM-03을 먼저 읽음)·재분석·사진을 한 Presenter에 더했다. 저장·삭제·재분석은 한 번에 하나만 돈다. 사진이 업로드 중이면 저장이 끝을 기다리고, FAILED면 저장하지 않고 `PHOTO_FAILED`를 보인다. 취소가 더티면 `discardPrompt`, 초안이 다시 깨끗해지면 편집이 끝난다. 이 중 `PurposePickerPresenter`(목적 시트용)는 새로 만들었다.
- **HomeFlowPresenter 확장:** review `confirm()`/`defer()`는 카드를 즉시 큐에서 빼고 ITEM-08을 뒤에서 보낸다(카드별 초안 `FlowCardDraft`). 성공만 `confirmed`/`deferred`로 센다. 실패는 카드를 맨 앞에 되돌리고 `SAVE_FAILED`, 409는 위 답변 2대로 처리한다. fill은 카드마다 `ItemDraft`를 두고 `saveFill()`이 결과를 기다린 뒤 넘긴다. `reanalyze()`는 PROCESSING이 되어 그룹에서 빠지므로 다음 카드로 간다. 요약은 `저장 n · 건너뜀 n`(+ ` · 다시 분석 n`)이다. 결정 결과는 **runtime 수명 scope**에서 게시한다(구현 판단 참고).
- **공용 helper:** 사진 선택·업로드·재시도·되돌리기는 `DraftPhotoUploads`, 초안→명령 매핑과 저장 오류→`DraftField` 매핑은 `DraftCommands`에 두고 상세·연속 처리 Presenter가 함께 쓴다.
- **runtime·DEBUG:** DEBUG에서 ITEM-04~08·MEDIA-01/02·PUR-01 SELECT는 FAKE, RELEASE는 UNAVAILABLE이다. Remote는 MockEngine 테스트에서만 조립한다. DEBUG hook은 `editItemElsewhere`(409), `failNextItemMutation(api, kind, code)`(ITEM-04~08·MEDIA-01/02 실패), `makeReanalyzable`, `delayNextReviewDecision`, `fakeMediaBytes(url)`이다. 제어용 호출(`control = true`)은 대기 중인 `failNext`/`delayNext`를 소비하지 않는다.
- **Fake:** 서버 B7 순서(id 400 → key 400 → body 422 → 404 → VERSION 409 → STATE 409 → 텍스트 422 → 참조 → 429)와 `ItemChangePlan`(바뀐 값만 USER, 검토 자동 확정, 무변경이면 version 유지)을 재현한다. 미디어는 소유자별 `FakeMediaRow`, 15분 만료, 10개 슬롯, `JpegPhoto.verify`로 READY/FAILED를 정하며 분석 이미지(`analysisImageUrl`)를 따로 보관해 사진 해제 시 되돌린다.

## 플랫폼 구현

### Android

- **상세:** ⋯ `WLMenu`(편집·삭제 / 분석 중은 삭제만, 규칙은 `EditText.menuActions`), 그 자리 편집(`WLUnderlineField` 브랜드·이름, 200 code point 입력 제한, `사진 변경` pill, 카테고리·목적 줄, 취소/저장 1:2), 정보 보완(`FillContent`: 점선 사진 칸·안내 카드·`다시 분석`은 REANALYZE 허용 때만·점선 줄·이름 입력), 변경 버리기 확인, 삭제 확인(`WLDialogSpec`에 `titleAction`·`body`·`confirmState`·`keepOpenOnConfirm`·`dismissBlocked`를 더함). 삭제 중에는 뒤로가기·스크림이 다이얼로그를 닫지 않는다.
- **목적 시트:** `PurposeSheet`. 행 탭은 즉시 선택·닫힘, `+ 새 목적 만들기`는 같은 시트에서 C6 만들기 폼(`PurposeCreateForm`을 internal로 열고 `onBack`·`closeDiscard`·`header` 추가)으로 바뀐다. 카테고리는 C5 `showCategoryPicker`를 재사용한다.
- **사진 인코딩:** `ActivityResultContracts.PickVisualMedia`(이미지만, API 30은 DocumentsUI 대체). `PhotoEncoder`가 `viewModelScope` 밖 스레드에서 bounds → EXIF orientation → sRGB ARGB_8888 디코드(2의 거듭제곱 sample) → 회전·반전·크기 한 번에 → 투명은 흰색 → JPEG 85에서 5 MiB 초과 시 60까지 단계 하향. 순수 계산은 `PhotoEncoding`(테스트 8개)이다. 인코딩·업로드 중에는 기기 미리보기와 "사진을 올리는 중" 배지, 실패는 `되돌리기`·`다시 시도`다.
- **인코딩 중 저장 잠금(`417ec42`):** 5b 리뷰(I1)에서 보완 흐름의 `저장하고 다음`이 사진 인코딩 중에 살아 있어 사진이 버려지는 틈이 나왔다(iOS는 `0ea5b7a`에서 이미 고침). `PhotoPicks`의 `waiting`이 인코딩부터 draft에 새 token이 보일 때까지 이어지고, 그동안 연속 처리 `저장하고 다음`·상세 `저장`은 진행 표시와 함께 잠기며 `사진 변경`은 숨는다. 상세 편집의 `취소`는 쓸 수 있다(인코딩을 취소한다). 인코딩 중인 사진을 취소할 때 "사진을 불러오지 못했어요"가 잘못 뜨던 문제도 함께 고쳤다(CancellationException 재throw).
- **imageKey 적용:** `ImageRequest.Builder.withCacheKey`는 **Coil `diskCacheKey`만** `product.imageKey`로 둔다. 메모리 key는 Coil 기본(URL + 크기)을 유지해 카드(EXACT)·상세·92dp 미리보기·44dp 삭제 썸네일이 각자 항목을 갖는다([QA-CLI-020](../../../learning/client/q-and-a/QA-CLI-020-image-memory-key-keeps-size.md)). 적용처: 상세 사진, C5 공유 상세 요청, 카테고리 카드·측정 요청, 홈 미리보기, 삭제 썸네일, 연속 처리 카드. C5 handoff는 URL에 묶인 그대로다.
- **연속 처리:** `ReviewStackMotion`이 던지기 시작에 `onThrow(direction)`(오른쪽 `confirm()`, 왼쪽 `defer()`)를 부른다. C7 모션·시간은 그대로다. `변경`은 C5 카테고리 시트·목적 시트를 열어 `changeCategory`/`changePurpose`를 부르고 카드는 `draft`를 위에 얹어 그린다(사용자가 바꾼 필드의 AI 안내 줄은 뺀다). 마지막 던지기 뒤 `phase == LOADING && current == null && passed > 0`이면 "마지막 결정을 저장하고 있어요"를 보인다. 보완 카드는 사진·이름·카테고리 입력, `저장하고 다음`, `다시 분석하기`(+ "또는 직접 입력"), 입력 오류, 요약을 갖는다. `rememberPickerSheets`(`feature/edit/PickerSheets.kt`)로 상세와 연속 처리가 시트를 공유한다.
- **DEBUG:** `DebugSeedImages.MediaFetcher`가 `https://media.wishlist.invalid/display/{id}`를 `runtime.debugControls()?.fakeMediaBytes(url)`로 응답한다(debug source set만, release에는 없음). `DebugBroadcasts`로 `editItem`·`failItem`(MEDIA_01/02 포함)·`holdPhoto`·`openItem`·`reanalyzable`·`delayReview`를 보낸다(정보 보완 상품은 상세 진입이 없어 `openItem`이 필요했다). `EditPhotoDebug.holdNextMs`는 업로드 중 화면 촬영용으로 main에 남아 있고 release에서는 동작하지 않는다.
- **문자열:** `values{,-en}/edit_strings.xml`(상세·편집), 연속 처리 문구는 기존 `home_flow_strings.xml`.

### iOS

- **상세:** `Features/Edit/`. ⋯ 메뉴(`EditText.menuActions`), 그 자리 편집(`ProductEditContent`, `WLUnderlineField`), `DraftTextSync`(오래된 draft echo가 사용자가 입력한 글자를 덮지 않게 함), 정보 보완(`ProductFillContent`), 변경 버리기 확인, `DeleteConfirmCard`(`WLDialogSpec.custom`으로 실시간 상태를 따르는 카드), 목적 시트(`PurposeSheet.swift`), `DetailEditHost`(알림·확인창·뒤로가기 guard·사진 picker·삭제 뒤 pop). 편집 중 뒤로가기·가장자리 스와이프는 `cancelEdit()`을 부른다.
- **사진:** SwiftUI `.photosPicker(matching: .images)` → `loadTransferable(Data)` → `JpegEncoder`(백그라운드, ImageIO thumbnail로 EXIF를 픽셀에 적용, 긴 변 ≤ 2048·확대 없음, 8bit sRGB 다시 그리기, 투명은 흰색, JPEG 0.85에서 5 MiB 초과 시 0.6까지 0.05씩) → `photoBytes(data:)` → `pickPhoto`/`pickFillPhoto`. 읽을 수 없는 byte는 "이 사진을 열 수 없어요"다.
- **인코딩 중 저장 잠금(`0ea5b7a`):** 사진을 고른 뒤 KMP가 pick을 게시하기 전(인코딩 중)에 `저장`을 누르면 pick이 버려지던 문제(리뷰 I1)를 `PhotoPickTracker`로 막았다. 인코딩이 시작되면 pick이 대기 상태가 되고 draft가 새 token을 보이거나 편집이 끝나거나 인코딩이 실패하거나 저장이 pick 없이 돌면 끝난다. `DetailEditBar`는 `saving || photoBusy`에서 `저장`을 잠그고, 사진 변경 pill은 busy 동안 숨긴다. 연속 처리 `저장하고 다음`·`건너뛰기`도 인코딩 중에는 잠긴다.
- **imageKey:** `RemoteImageLoader.image(for:frame:scale:fill:cacheKey:)`가 메모리 항목 이름을 `cacheKey ?? url`로 짓는다. 상세·삭제 썸네일·홈 todo 카드·연속 처리 카드가 `product.imageKey`를 넘긴다. C5 handoff(`DetailSharedPhoto`, `bestCached` URL 색인)와 C5/C6 목록 loader는 URL key 그대로다(구현 판단 참고).
- **연속 처리:** `ReviewCardStack.onPass`를 `onThrow(direction)`으로 바꿔 던지기 시작에 `confirm()`/`deferCard()`를 부른다. `변경`은 C5 카테고리 시트·목적 시트를 열고, 시트 결과가 돌아올 때 그 카드가 아직 맨 앞인지 확인해 아니면 무시한다. 보완 카드는 `FillCardContent`(사진·이름 `WLInput`+`DraftTextSync`·카테고리·오류·`저장하고 다음`·`다시 분석하기`·`건너뛰기`)이고 카드가 바뀔 때마다 C7 §5 넘김을 재생한다(버튼 320ms 잠금, 키보드·picker 닫기). 새 문구는 `FlowSaveText`에 모았다. `HomeFlowOwner.pass()`는 없앴고(KMP의 `pass()` alias는 남아 있음) C7 테스트 3개를 새 의미(`확정 n · 보류 n`, `저장 n · 건너뜀 n`)로 고쳤다.
- **DEBUG:** `FakeMediaProtocol`(`Debug/SeedImageProtocol.swift`)이 `media.wishlist.invalid`를 `fakeMediaBytes(url:)`로 응답한다. Release 바이너리에는 이 host 문자열도 `wl.c8.screen`도 없다(`strings` 확인). UI 자동 조작 도구가 없어 DEBUG 전용 launch argument `-wl.c8.screen <state>`(상세 상태 14종·실행 11종·`flow-*`)가 실제 owner에 같은 intent를 넣어 화면을 열었다(C7 `-wl.c7.screen`과 같은 방식).
- **문자열:** `Localizable.xcstrings`에 상세·편집 50키, 연속 처리 6키를 더하고 C7 임시 4키(`flow.summary.passed`·`flow.summary.skipped`·`flow.review.notice`·`flow.fill.notice`)를 뺐다. 새 파일은 `project.pbxproj` group에 등록했다.

## 최종 리뷰와 수정 wave

브랜치 전체 최종 리뷰(`b795783..417ec42`)는 "Ready with fixes"였다. 공용 KMP의 세션·409·재시도·RELEASE 분리·C5/C7 비회귀는 통과했고, 지적은 플랫폼 쪽이었다. 한 번의 수정 wave(`f9dd720`, `0847efb`)로 다음을 고쳤다.

- **I-1 사진 선택과 다시 분석 경합:** 사진 pick이 대기(인코딩·iOS iCloud 로드) 또는 업로드 중이면 `다시 분석하기`(연속 처리·상세 보완)를 잠근다. iOS는 사진을 고르는 즉시(`loadTransferable` 전) tracker를 시작한다. Presenter가 받지 않은 pick(같은 token으로 다시 idle, 또는 재분석 시작)은 대기를 끝내고 "사진을 올리지 못했어요"를 보인다. 저장이 멈춘 채 남거나 사진이 조용히 버려지지 않는다. UI에서는 이제 이 drop 경로에 닿지 않고 단위·owner 테스트로만 확인했다.
- **I-2 Android 시트 결과 카드 고정:** 카테고리·목적 시트를 연 카드(item id)를 기억해, 시트가 닫힐 때 맨 앞 카드가 바뀌었으면(실패한 카드가 되돌아온 경우) 결과를 버린다(iOS와 같은 규칙).
- **M1:** Android 사진 디코드의 `OutOfMemoryError`도 "이 사진을 열 수 없어요"로 처리한다(CancellationException은 재throw).
- **M2:** iOS 검토 카드도 `변경`으로 바꾼 필드의 "AI가 …" 줄을 뺀다(Android `aiLine`과 같음).
- **M3 문구 통일:** 보드에 문구가 없는 상태의 두 플랫폼 문구를 하나로 맞췄다. C8 이전에 같은 뜻의 문구가 있으면(★) 그것을 썼다.

| 상태 | 문구 |
| --- | --- |
| 검토 카드 저장 실패 복귀 | 저장하지 못해 이 상품을 다시 보여 드려요 |
| 저장 실패 | ★ 저장하지 못했어요. 다시 시도해 주세요 (C5) |
| 오프라인 | 연결이 불안정해 저장하지 못했어요. 다시 저장해 주세요 |
| 열 수 없는 사진 | 이 사진을 열 수 없어요 |
| 재분석 제한(Retry-After 없음 / 있음) | 잠시 뒤에 다시 분석할 수 있어요 / {n}초 뒤에 다시 분석할 수 있어요 |
| 재분석 실패(상세·연속 처리) | 다시 분석을 시작하지 못했어요 |
| 삭제 실패 | ★ 지우지 못했어요 (C4) |
| 삭제 정보(ITEM-03 영향) 조회 실패(`삭제`를 누르기 전) | 삭제 정보를 불러오지 못했어요 |
| 업로드 중 표시 | 사진을 올리는 중 |
| 사진 미반영 | 사진을 올리지 못했어요 |

### 코드 리뷰 반영 (2026-12-02)

- **되돌리기 미리보기:** A를 올린 뒤(READY) B를 골라 실패하고 `되돌리기`를 누르면 draft는 A(이전 token)로 돌아가는데, 두 플랫폼 모두 B의 로컬 미리보기를 계속 보였다(저장하면 A가 올라감). 미리보기를 pick token별로 기억하는 `PickedPreviews`(Android `PhotoPicks.kt`, iOS `EditText.swift`)를 두어, 전에 본 token으로 돌아오면 그 미리보기를 다시 보이고 새 token만 생긴 `다시 시도`는 지금 미리보기를 유지한다. token이 없어지면(유지·빼기·편집 끝) 기억을 비운다.
- **상세 다시 분석 409:** 상세의 ITEM-06 409(`WISHLIST_ITEM_STATE_CONFLICT` 등)는 ITEM-03을 다시 읽어 최신 항목을 보이고 "다시 분석을 시작하지 못했어요"를 띄운다(연속 처리 카드와 같다). 이전에는 낡은 항목에 `다시 분석`이 계속 남았다.
- **Android 상세 공유 사진:** Coil 요청을 주소와 cache key 둘 다로 기억한다.
- **남긴 것:** 연속 처리 보완 저장에서 MANUAL_COMPLETE가 없고(ITEM-04 경로) 바뀐 값도 없으면 `저장하고 다음`이 아무 알림 없이 그대로 남는다. 건너뛰기로 볼지·안내를 띄울지는 제품 결정이 필요해 고치지 않았다.

### PR #29 자동 리뷰 반영 (2026-12-04)

`e0138df` 기준 자동 리뷰의 P1 1건과 P2 5건을 실제 코드로 확인했다. 모두 맞는 지적이어서 고쳤다. 가능한 곳은 실패하는 테스트를 먼저 썼다.

- **[P1] Android 보완 카드의 사진이 회전 뒤 사라짐:** 카드와 사진 draft를 기억하던 `PreviewFollow`가 화면의 `remember`에 있었다. 회전으로 화면이 다시 그려지면 첫 관찰이 "다른 카드"로 읽혀 `forgetPhoto()`가 불렸고, KMP draft에는 고른 사진이 남은 채 미리보기와 `다시 시도`·`되돌리기`만 사라졌다. 이제 이 기억은 `HomeFlowOwner`(ViewModel)의 `observeCard`에 있어 회전을 넘어 유지된다.
- **[P2] Android 인코딩 중 `건너뛰기`:** 사진을 고를 때 카드 id를 기억한다. 인코딩이 끝났을 때 그 카드가 이미 앞에 없으면 다음 카드에 넘기지 않고 조용히 끝낸다(iOS `pickCardID`와 같다). `PhotoPicks`의 deliver는 `Boolean?`이고, null은 "카드가 떠남, 안내 없이 끝냄"이다.
- **[P2] 상세 `다시 분석` TIMEOUT 뒤 남은 key:** ITEM-06 key를 발급할 때의 item version과 함께 둔다. 보이는 항목의 version이 바뀌면(앞선 동작이 서버에서 실행됐을 수 있음) 다음 탭은 새 key를 쓴다. 같은 version에서의 재시도는 여전히 같은 key다. 연속 처리 카드의 key는 이때 바꾸지 않았고, 두 번째 리뷰 반영에서 같은 규칙으로 고쳤다(아래).
- **[P2] Android 이름·브랜드 칸 조합 중 자르기:** 편집 브랜드·이름, 상세 보완 이름, 연속 처리 보완 이름 칸이 `TextFieldValue`를 쓴다(`WLUnderlineField`에 `TextFieldValue` overload를 더함). `limitDraftText`는 IME 조합 중에는 자르지 않고, 확정된 글자만 200 code point로 자른다(C5 규칙, `WLInput`과 같음).
- **[P2] iOS 보완 이름 칸 조합 중 자르기:** `DraftInlineField`에 `WLInputCompositionProbe`를 달았다. marked text가 있는 동안에는 자르지 않고, 조합이 끝났다는 알림에서 다시 맞춘다. 판단은 `DraftTextLimit.limited`에 모아 테스트한다.
- **[P2] iOS 저장 대기 테스트:** `testFillPhotoKeepsTheSaveWaitingUntilThePickLands`가 사진을 고르는 중에 `saveFill()`을 불러 저장되지 않는지 확인한다. 사진이 반영된 뒤에는 저장된 항목의 `imageMediaId`가 고른 사진인지 확인한다. `HomeFlowOwner.saveFill()`의 `guard !pick.busy`를 지우면 이 테스트가 실패하는 것을 확인했다.
- **실패 테스트 먼저:** KMP `aKeptReanalyzeKeyIsNotReusedOnceTheItemMovedOn`은 고치기 전에 `key-1`을 다시 보내 실패했다. Android `FillPhotoOwnerTest.aPickLandingAfterItsCardWasSkippedNeverReachesTheNextCard`는 카드 확인을 빼면 실패했다. 회전(P1)은 Compose 화면 재생성이라 단위 테스트로 재현하지 못했다. 대신 owner가 같은 카드를 다시 관찰해도 사진을 유지하는지를 `aScreenComposedAgainKeepsThePickOfTheSameCard`로 확인한다. 두 플랫폼의 조합 중 자르기는 IME가 필요해, 판단 함수만 테스트했다.

## 구현 판단 (Ruling)

진행 기록의 `Ruling:` 항목을 옮긴다. 끝의 "비용"은 틀렸을 때 고치는 비용이다.

1. **플랫폼 병렬 진행:** Android(Task 5)와 iOS(Task 6)를 병렬로 진행했다. iOS는 격리 worktree에서 만들어 이 브랜치에 cherry-pick했다(`474a80a`→`1cc5e18`, `c279117`→`0ea5b7a`, `8d7536a`→`dd543ee`). 디렉터리가 겹치지 않았다. 비용은 shots 문서나 pbxproj의 merge conflict 정도다.
2. **T1 Fake의 mediaId:** Task 2 전까지 `mediaId` Set은 `MEDIA_NOT_AVAILABLE`이다. T1이 혼자 완결되게 했고, Task 2가 이 분기를 교체했다.
3. **imageMediaId 캐시 열:** 서버가 캐시 key를 `imageMediaId`로 정하므로 localdb에 열을 더했다(v4). 비용은 작은 schema migration 하나였다.
4. **ItemChanges 버림:** 버퍼 64를 넘으면 오래된 것을 버린다. 소비자는 이벤트를 힌트로, item payload를 최신으로 본다. 비용은 다음 refresh 전 patch 하나를 놓칠 수 있다는 것이다.
5. **PUT 412 = 이미 올라감:** 객체는 media마다 한 번만 쓰이므로 받아들인다. 비용은 없다고 본다.
6. **미리보기 imageMediaId 미모델링:** `PurposePreview`·HOME 미리보기는 작은 썸네일이라 URL로 key한다. Remote에서 썸네일 cache miss가 날 수 있다(알려진 한계).
7. **Task 3 minor 일괄 반영:** `cancelEdit`·편집 중 재분석 같은 플랫폼 계약을 바꾸는 minor(m2~m9)를 Task 4 전에 같은 구현자로 묶어 처리했다. 비용은 한 번의 추가 라운드다.
8. **마지막 던지기 뒤 LOADING 유지:** 마지막 던지기 뒤 진행 중 결정이 끝날 때까지 `LOADING`, 그 뒤 `DONE`이다. 요약은 성공만 센다(답변 2). 비용은 즉시 요약 대신 잠깐 스피너다.
9. **재분석 실패 안내:** 같은 `SAVE_FAILED`로 뭉치지 않고 `REANALYZE_FAILED` notice를 더했다(상세·연속 처리). 비용은 enum 값 하나다.
10. **`restart()` 대기:** 결정이 진행 중이면 `restart()`를 무시하고 `counted` 보정 경로를 없앴다(UI에서 닿지 않고 집계 오류의 원인이었다).
11. **결정은 runtime scope:** optimistic ITEM-08 결정을 runtime 수명 scope에서 돌려 화면을 닫아도 던진 카드의 저장이 취소되지 않게 했다. 비용은 화면이 닫힌 뒤 저장이 끝날 수 있다는 것이다(`ItemChanges`로만 보임).
12. **플랫폼 phase A/B 분리:** 각 플랫폼 Task를 phase A(상세·편집·보완·삭제·목적 시트·사진·imageKey·DEBUG media)와 B(연속 처리 + 전체 검증)로 나눠 구현자 context를 줄였다. 비용은 플랫폼마다 dispatch 한 번이다.
13. **DEBUG hook 추가:** 두 플랫폼 모두 MEDIA 실패와 `다시 분석`을 기기에서 볼 수 없어 `failNextItemMutation(MEDIA_01/02)`·`makeReanalyzable`을 작은 KMP 커밋(`d9eca2b`)으로 더했다.
14. **목록 loader는 URL key:** C5/C6 목록 loader는 C5 handoff의 원천이므로 URL key를 유지하고, 상세·편집·연속 처리만 `imageKey`를 쓴다. 비용은 Remote 서명 URL이 바뀔 때 목록 cache miss다.
15. **Android minor 흡수:** Android 리뷰 M2(영향 조회 실패 문구)·M3(삭제 중 다이얼로그 닫힘)는 phase B가 이미 건드리는 파일에서 고쳤다(`1d17840`).
16. **iOS cherry-pick 시점:** Android 5b가 끝난 뒤에 cherry-pick했다(같은 worktree에서 구현자가 커밋 중일 때 동시 git 작업을 피함). 비용은 대기 시간뿐이다.
17. **문구 표(M3):** 보드에 없는 상태의 문구는 controller가 정했다. 같은 뜻의 C8 이전 문구가 있으면 그것을 우선했다. 제품 동작은 바뀌지 않으며 틀리면 문자열만 고친다.
18. **RELEASE APK의 Fake media 문자열:** Android release APK에 `media.wishlist.invalid` 문자열이 남는다. 공용 모듈 Fake의 URL 상수가 함께 컴파일되기 때문이며, RELEASE는 C8 API를 UNAVAILABLE로 묶어 쓰이지 않는다(기존 공용 Fake와 같은 방식). iOS Release 바이너리에는 이 문자열이 없다.

그 밖의 구현 판단:

- **수용한 편차(Task 3):** 목적 입력은 `DraftField.PURPOSE`, 409 뒤 편집이 끝나면 `SAVE_FAILED`, 카테고리 머리 re-read는 (아래 한계에 적은 대로) 범위를 좁혔다.
- **보완 요약의 다시 분석 수**와 **카드 AI 안내 줄**은 보드에 없는 표시라 구현 판단이다(설계 문서 참고).

## 검증

### 작업별 건수 (보고서 기준)

| Task | 커밋 | shared host / iOS sim | Android unit | iOS XCTest |
| --- | --- | --- | --- | --- |
| 1 계약 | `4b05681` | 843 / 840 | 270 | — |
| 2 사진·업로드 | `72bd602` | 908 / 905 | 270 | — |
| 3 상세 Presenter | `28749b2`, `5676eac`, `a6dd959` | 947→958 / 944→955 | 270 | — |
| 4 연속 처리 | `155ec55`, `8817789` | 983→992 / 980→989 | 270 | — |
| DEBUG hook | `d9eca2b` | 994 / 991 | — | — |
| 5a Android 상세 | `c9761d0`, `a539345` | — | 287 (lint 0 errors / 27 warnings) | — |
| 5b Android 연속 처리 | `1d17840`, `8129942` | — | 294 (lint 0 / 27) | — |
| 6a iOS 상세 | `1cc5e18`, `0ea5b7a` | — | — | 324 → 330 |
| 6b iOS 연속 처리 | `dd543ee` | — | — | 338 |
| 5b 수정 | `417ec42` | — | 299 (lint 0 / 27) | — |
| 최종 수정 wave | `f9dd720`, `0847efb` | — | 310 (lint 0 / 27) | 345 |

실패·오류 0. 2026-10-24 C7(shared 788, Android 251, iOS 288) 대비 shared 994, Android 310, iOS 345로 늘었다. 건수는 각 구현자가 낸 값이고 서로 다른 기준 commit에서 쟀다.

### 최종 검증

2026-10-28, controller가 직접 실행했다. 실패·오류 0.

| 항목 | 기준 commit | 결과 |
| --- | --- | --- |
| `:shared:allTests` | `417ec42` (이후 `client/shared` 변경 없음) | Android host 994, iOS simulator(arm64) 991 |
| `:shared:linkReleaseFrameworkIosArm64` | `417ec42` | 성공 |
| `:android:testDebugUnitTest` / `testReleaseUnitTest` | `0847efb` | 310 / 310 |
| `:android:assembleDebug` / `assembleRelease` | `0847efb` | 성공 |
| `:android:lintDebug` | `0847efb` | 0 errors / 27 warnings (C7과 같음) |
| iOS `xcodebuild test` (`C8 iPhone 17 Pro`, `CODE_SIGNING_ALLOWED=NO`) | `0847efb` | 345 tests, TEST SUCCEEDED |
| iOS Release iphonesimulator build | `0847efb` | BUILD SUCCEEDED, 바이너리에 `media.wishlist.invalid`·`wl.c8.screen` 없음 |
| `python3 client/tools/gen_tokens.py --check` | `0847efb` | 통과 |
| `git diff --check b795783..HEAD` | `0847efb` | 통과 |

`0847efb`의 Android task는 구현자가 같은 commit에서 막 실행한 결과라 Gradle이 up-to-date로 판단했고, 테스트 결과 파일(310/310)로 확인했다.

### 리뷰 반영 뒤 검증 (2026-12-03~04)

PR #29를 연 뒤 코드 리뷰 수정 두 커밋(`948fa7b`, `5dd451c`)을 더했다. 모두 PR head `5dd451c`에서 실행했고 실패·오류·skip은 0이다. JDK는 Homebrew openjdk 17이다.

| 항목 | 실행 환경 | 결과 |
| --- | --- | --- |
| CI android job과 같은 6개 작업(`:android:testDebugUnitTest` `testReleaseUnitTest` `lintDebug` `assembleDebug` `assembleRelease`, `:shared:testAndroidHostTest`) | 별도 macOS 계정, GitHub에서 새로 받은 소스, 2026-12-03 | BUILD SUCCESSFUL, 151 tasks 실행. 로그에 테스트 건수·lint 경고 수는 없다 |
| `:android:testDebugUnitTest` | 이 worktree, 2026-12-03 | 311 tests (JUnit XML) |
| `:shared:testAndroidHostTest` | 이 worktree, 2026-12-03 | 996 tests (JUnit XML) |
| iOS `xcodebuild test` (전용 시뮬레이터 iPhone 17 Pro · iOS 26.5, 앱 접근성 켬, `CODE_SIGNING_ALLOWED=NO`) | 이 worktree, 2026-12-04 | 346 tests, TEST SUCCEEDED |

`0847efb` 대비 Android 310→311, shared Android host 994→996, iOS 345→346이다. 리뷰에서 더한 테스트만큼 늘었다. 실행하지 않은 것은 `:shared:allTests`의 iOS simulator 전체(리뷰 중 관련 Presenter 테스트만 실행), iOS Release build, 기기 확인, CI 수동 실행이다.

### PR #29 자동 리뷰 반영 뒤 검증 (2026-12-04)

PR head `6b195ba`(develop `52c49ba` 위로 rebase한 뒤) 위에 고친 작업본에서, 이 worktree에서 실행했다. 실패·오류·skip은 0이다. JDK는 Homebrew openjdk 17이다. 이 날부터 Gradle은 `--no-watch-fs`로 돌렸다. file watching이 바뀐 소스를 놓쳐 `compileAndroidMain`을 UP-TO-DATE로 건너뛴 일이 있었기 때문이다.

| 항목 | 결과 |
| --- | --- |
| `:shared:allTests` | Android host 997, iOS simulator(arm64) 994 |
| `:android:testDebugUnitTest` / `testReleaseUnitTest` | 314 / 314 |
| `:android:lintDebug` | 0 errors / 27 warnings (이전과 같음) |
| `:android:assembleDebug` / `assembleRelease` | 성공 (162 tasks) |
| iOS `xcodebuild test` (전용 시뮬레이터 iPhone 17 Pro · iOS 26.5, 앱 접근성 켬, `CODE_SIGNING_ALLOWED=NO`) | 347 tests, TEST SUCCEEDED |

리뷰 전(`5dd451c`) 대비 Android 311→314, shared Android host 996→997, iOS 346→347로, 더한 테스트만큼 늘었다. 실행하지 않은 것은 iOS Release build, 기기 확인, CI 수동 실행이다.

### PR #29 두 번째 자동 리뷰 반영 (2026-12-06)

`69955a6` 기준 재리뷰는 이전 P1 1건·P2 5건이 모두 해결됐다고 확인했고, P2 3건을 새로 냈다. 모두 맞는 지적이어서 고쳤다.

- **[P2] 연속 처리 보완 카드의 재분석 key:** 상세에만 적용했던 version 묶음을 `HomeFlowPresenter`에도 적용했다. TIMEOUT 뒤 같은 카드가 새 version으로 돌아오면 다음 `다시 분석하기`는 새 key를 쓴다. 고치기 전에 `HomeFlowSavingTest.aKeptReanalyzeKeyIsNotReusedOnceTheCardMovedOn`이 옛 key를 세 번 보내 실패하는 것을 확인했다.
- **[P2] kmp.md의 ITEM-06 key 규칙:** version 조건을 적었다.
- **[P2] 남은 minor의 iOS 사진 무시 서술:** 지금 코드(버리고 알림)에 맞게 고쳤다.
- **에뮬레이터 확인(2026-12-06, 새 API 36 AVD, DEBUG Fake, 실기기 아님):** 정보 보완 카드에서 사진 선택 뒤 회전, 업로드 실패(`failItem MEDIA_01`) 뒤 회전 모두 미리보기와 `다시 시도`·`되돌리기`가 남았고, 회전 뒤 `다시 시도`로 업로드가 끝났다. 회전마다 Activity가 다시 만들어진 것을 `wm_on_create_called`로 확인했다. `holdPhoto 8000` 중 `건너뛰기` 뒤 다음 카드에 사진이 붙지 않았다.
- **검증:** `:shared:allTests` Android host 998·iOS simulator 995, `:android:testDebugUnitTest`/`testReleaseUnitTest` 314/314, 실패·skip 0. iOS XCTest·빌드는 수동 CI(`client-checks`)로 확인한다.

### PR #29 세 번째 자동 리뷰 반영 (2026-12-06)

`eafadf2` 기준 재리뷰는 앞선 P2 3건이 모두 해결됐다고 확인했고, P2 4건을 새로 냈다. 모두 맞는 지적이어서 고쳤다. 리뷰를 다시 돌리지 않고 테스트와 CI로 확인한 뒤 병합하기로 했다(사용자 결정).

- **[P2] iOS 정보 보완 카드 사진 변경:** 고른 사진의 업로드가 끝난(`.ready`) 미리보기 아래에 `사진 변경` pill을 두어 `openPicker`를 연다. Android `사진 변경`, iOS 상세 편집과 같다.
- **[P2] Android 카드 전환 중 버튼 잠금:** 앞 카드 id가 바뀌면(저장·재분석·건너뛰기) 320ms 동안 `건너뛰기`·`저장하고 다음`·`다시 분석하기`를 막는다(iOS와 같음). 회전으로 화면이 다시 그려질 때는 잠그지 않는다. `다시 분석하기`도 잠금을 보게 했다.
- **[P2] Android 삭제 중 회전 뒤 실패 문구:** 삭제 확인이 다시 열릴 때 Presenter가 `DELETING`이면 `삭제`를 누른 것으로 본다. 회전 뒤 ITEM-05 실패도 "지우지 못했어요"다.
- **[P2] 변경 알림 재조회와 사용자 새로고침:** `ChangeReread`가 진행 중 읽기를 기다리는 사이 다른 읽기(사용자 새로고침)가 시작됐으면 조용한 재조회를 건너뛴다(`awaitReadInFlight`). 목적 상세·목적 탭·카테고리 목록에 같게 적용했다. `ItemChangePropagationTest`의 세 테스트가 고치기 전 4번째 조회로 실패하는 것을 확인했다.
- **검증:** `:shared:allTests` Android host 1001·iOS simulator 998, `:android:testDebugUnitTest`/`testReleaseUnitTest` 314/314, `:android:lintDebug` 0 errors / 27 warnings(이전과 같음), `:android:assembleDebug` 성공. iOS `xcodebuild test`(iPhone 17 Pro 시뮬레이터, `CODE_SIGNING_ALLOWED=NO`) 347 tests, TEST SUCCEEDED. Android 잠금·삭제 문구는 Compose 화면 상태라 단위 테스트를 더하지 않았고 기기 확인도 하지 않았다.

### 기기·시뮬레이터 확인

- **Android(Pixel 5 API 30 복제 AVD, `emulator-5580`, DEBUG Fake):** ⋯ 메뉴, 편집·저장(카테고리·목적 시트), 더티 취소→버리기 확인, 목적 시트 선택·해제·새로 만들기, 회전된 EXIF JPEG 선택→업로드→DEBUG media host 표시(회전이 픽셀에 반영됨), `고른 사진 빼기`, MEDIA-01 실제 Fake 실패→`다시 시도`→저장, ITEM-04 실패(`SAVE_FAILED`)·409(`CHANGED_ELSEWHERE`, 입력한 이름 유지), 삭제·삭제 실패, 분석 중 삭제만, 정보 보완→ITEM-07로 READY, `다시 분석`→분석 중, 연속 처리 확정·보류·`변경`·ITEM-08 실패 복귀·마지막 결정 저장 중·요약, 보완 오류·사진·다시 분석·요약. C5 카드→상세→뒤로 동작을 C8 이전 `8817789`와 같은 시드로 비교해 차이가 없음을 확인했다.
- **iOS(`C8 iPhone 17 Pro` 시뮬레이터, DEBUG Fake):** `-wl.c8.screen` hook으로 위와 같은 경로를 정지 화면으로 확인했다. `simctl addmedia`로 넣은 사진으로 시스템 PhotosPicker가 열리는 것까지 보았고, 고르기 경로는 실제 인코더로 `pickPhoto(data:)`를 돌려 확인했다.

### 미검증

- 실서버(Remote 전부), Firebase·실제 인증, 실기기.
- iOS의 실제 손가락 스와이프·탭, 시스템 PhotosPicker 안에서 사진 고르기. Android는 API 30이라 실제 Photo Picker가 아니라 DocumentsUI 대체를 썼다.
- 연속 처리의 409 `CHANGED_ELSEWHERE` 안내를 기기에서 본 적이 없다(KMP 테스트와 문구 단위 테스트만). 연속 처리의 `REANALYZE_LIMITED`·`REANALYZE_FAILED`도 기기에서 보지 못했다.
- 화면 회전, 모션 시간(기기 부하가 load 13~80이라 판단하지 못함), TalkBack·VoiceOver 점검.
- MockEngine은 클라이언트 wire 검증이며 실서버 검증이 아니다. 서버 구현·DB·실제 GCS signed URL 동작은 확인하지 않았다.
- LOADING_IMPACT, 목적 시트 로드 오류·재시도, 삭제 중 뒤로가기는 기기에서 보지 못했다(코드 경로·단위 테스트).

## 사고 기록

Android phase A 중 구현자가 serial 없이 `./gradlew :android:installDebug`를 실행해 연결된 두 에뮬레이터에 DEBUG APK가 설치됐다. 그 하나가 **다른 세션이 쓰던 `emulator-5554`** 였다. 데이터는 지우지 않았고 앱 설치(덮어쓰기)만 일어났다. 이후 모든 adb 명령은 `-s emulator-5580`을 붙였고 Gradle install task는 쓰지 않았다. 최종 수정 wave 중에는 `emulator-5554`가 꺼져 있는 것을 확인했다. 그 작업의 adb 명령은 목록 조회(`adb devices`)를 빼면 모두 `-s emulator-5580`이었고 임시 에뮬레이터도 밖에서 두 번 종료되어, 원인은 확인하지 못했다(5554 사용자에게 확인 필요). 5554가 쓰던 AVD는 읽기 전용이 아니어서 같은 AVD를 둘 띄울 수 없었으므로 임시 복제 AVD(`Pixel_5_API_30_C8`)를 포트 5580에 띄우고 끝난 뒤 지웠다. iOS는 전용 시뮬레이터만 썼다.

## 알려진 한계와 미룬 minor

- **Presenter·계약:**
  - 진행 중인 페이지 읽기가 변경 전 카드 값을 되돌릴 수 있다(다음 refresh에서 회복, Task 3 m1).
  - `PurposeDetailPresenter`의 머리 re-read가 membership 필터 없이 변경마다 돈다.
  - runtime이 닫히며 취소된 결정은 `UNAVAILABLE`이 되어 카드가 `SAVE_FAILED`로 돌아온다(이때 Presenter는 보통 없다).
  - 편집용 공개 `ItemEdit`·`ReviewCommand`의 `require`는 Swift에서 보인다(M4). 변경 repository 6종의 non-snapshot 오버로드 boilerplate(M5).
  - Fake: 교체한 `putItem`이 `analysisImageUrl`을 잃는다(디버그 시드 한정, m4), 객체 저장소가 ready로 게이트되지 않아 닫힌 runtime에서 PUT이 3초 재시도(m3), Fake 객체 content type은 signed headers에서 읽는다(m6).
- **미리보기 key:** `PurposePreview`·HOME 미리보기·C5/C6 목록 loader는 URL로 key한다. 사진을 바꾼 상품이 Remote에서 썸네일 cache miss를 낼 수 있다.
- **Android:**
  - 슬라이드 중 나가는 카드의 값이 되돌아 보임, 날아가는 카드의 `변경` 행이 깜빡임.
  - 연속 처리 문자열이 `edit_strings.xml`이 아니라 `home_flow_strings.xml`에 있다. `EditPhotoDebug`(다음 pick 붙잡기 DEBUG hook)가 main source set에 있다(release에서 아무도 설정하지 않아 동작하지 않음).
  - 알림 pill이 사진 틀·카드 위쪽과 겹친다(기존 C4 알림 패턴). `사진 보관함에서 고르기`가 200dp 메뉴에서 두 줄이 된다.
  - 이전 빌드와 같은 기존 현상: 목록이 돌아올 때 사진을 다시 측정(fetch), 사진 상세에서 돌아온 뒤 카테고리 탭 막대가 보이지 않음.
- **iOS:**
  - `previewBeforePick`이 다음 `begin`까지 남는다.
  - 알림 pill이 되돌아온 카드 위쪽과 겹친다(Android도 같음). `imageMediaId`만 있고 URL이 없으면 빈 사진 추가 칸이 보인다(Android도 같음).
  - 테스트: `FlowSaveTests`의 검증 오류 단언이 조건부이고, 던지기 방향→intent를 확인하는 view 테스트가 없다. DEBUG media host가 byte를 하나씩 복사한다. 6a 테스트는 구현과 함께 쓰였고 RED를 먼저 보지 않았다.
  - `저장`은 항상 활성이고 변경이 없으면 편집만 끝난다(보드에 비활성 상태 없음).
- **TIMEOUT 뒤 실제로 저장된 요청:** 재시도가 옛 version으로 409를 받아 검토·보완 카드는 조용히 빠지고 `확정/저장 n`에 세지 않는다. 상세 편집은 자기 변경에 "다른 곳에서 바뀐 내용을 불러왔어요"를 보인다. 답변 2·3을 그대로 따른 결과이며 요약 수는 하한이다.
- **최종 수정 뒤 남은 minor:** (저장·재분석 중 고른 사진은 이제 iOS도 Android처럼 버리고 알린다: 연속 처리 `HomeFlowOwner`의 `photoDropNotices`, 상세 `ItemDetailPresenterOwner`. 처음 기록한 "iOS는 알림 없이 무시"는 PR #29 두 번째 리뷰에서 바로잡았다.) iOS owner 테스트 하나(`testAPickArrivingDuringReanalysisIsDroppedWithANotice`)가 시간에 기대 약하다. Android 상세 `다시 분석` pill은 draft의 PREPARING/UPLOADING을 보지 않는다(닿지 않음). 영어 Retry-After 문구가 Android `%1$d s`, iOS `%d seconds`로 다르다.
- **보드와 다른 점:** 정보 보완 안내는 C4 문구("상품 정보를 다 가져오지 못했어요"), `다시 분석`은 REANALYZE 허용일 때만, remaining 0의 삭제 도움말·사진 선택 메뉴·업로드·실패 overlay·마지막 결정 저장 문구·반환 카드 알림은 보드에 없는 구현 기본값이다.
- **iOS 스크린샷**은 402×874pt, Android는 1080×2340이다. 보드 390×844와 다르다.

## 커밋

- `d48e716` docs: C8 상품 변경 흐름 설계와 구현 계획
- `4b05681` feature(kmp): 상품 변경 명령 계약 연결
- `72bd602` feature(kmp): 사진 정리와 업로드 계약
- `28749b2`, `5676eac`, `a6dd959` feature·bugfix(kmp): 상품 편집·삭제·재분석 Presenter와 리뷰 보완
- `155ec55`, `8817789` feature(kmp): 연속 처리 확정·보류·보완 저장, 리뷰 보완
- `c9761d0` feature(android): 상품 편집·보완·삭제·사진 화면
- `d9eca2b` feature(kmp): C8 확인용 DEBUG 실패·재분석 hook
- `a539345` bugfix: Android 사진 cache key 크기 보존
- `1d17840`, `8129942` bugfix·feature(android): 삭제 확인 보완, 연속 처리 확정·보류·보완 저장 화면
- `1cc5e18`, `0ea5b7a`, `dd543ee` feature·bugfix(ios): 상품 편집·보완·삭제·사진 화면, 사진 인코딩 중 저장 잠금, 연속 처리 화면
- `417ec42` bugfix: Android 보완 저장 사진 인코딩 중 잠금
- `f9dd720` bugfix: C8 안내 문구 두 플랫폼 통일
- `0847efb` bugfix: 사진 선택과 다시 분석 경합·시트 결과 카드 고정
- `docs: C8 상품 변경 흐름 구현 기록` (이 문서와 아키텍처·Q&A·INDEX 갱신)
- `948fa7b` bugfix: C8 리뷰 반영 삭제 영향 조회·목적 중복·iOS 안내 문구
- `5dd451c` bugfix: C8 리뷰 반영 되돌리기 사진 미리보기·상세 재분석 409 재조회
- `bugfix: C8 PR 리뷰 반영 회전 뒤 사진·건너뛰기 사진·재분석 key·조합 중 자르기` (PR #29 자동 리뷰 P1·P2, 이 문서의 반영·검증 절)
