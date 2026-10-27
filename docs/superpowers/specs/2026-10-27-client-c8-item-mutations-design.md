# C8 상품 변경 흐름 설계

> 2026-10-27 · 브랜치 `client/c8-item-mutations`, 시작 develop `b795783`(C5 PR B #22, C7 #25, B9 #26 병합 후). 서버 B10(`server/b10-archive-lifecycle`)은 별도 세션이며 C8은 기존 B6/B7 계약만 쓴다.

## 범위와 근거

[로드맵](2026-10-05-client-implementation-roadmap-design.md) C8: 상품 편집·직접 보완·검토 결정·삭제·재분석·사진 업로드(FProductEdit/PurposeSheet/Fill/FillEdit/DeleteConfirm, FHomeReviewFlow·FHomeFillFlow의 C7 임시 동작 교체). 기준 계약은 [B7 상품 사용자 변경](../../architecture/server/wishlist-item-mutation-api.md)(ITEM-04~08, ITEM-03 `deletionImpact`), [B6 사진 업로드](../../architecture/server/media-upload-api.md)(MEDIA-01/02, 표시 URL), [B3 PUR-01 SELECT](../../architecture/server/purpose-management-api.md#pur-01-목록), [B2 CAT-01 SELECT·CAT-03](../../architecture/server/category-management-api.md)이다. 제품 규칙은 [상품 확인과 편집](../../product/inspect-and-edit-a-product.md), [구매 후보 정리](../../product/organize-candidates.md), [B7 결정](../../history/product-planning/mvp/decisions/b7-item-mutation-policy-2026-10-14.md), [B6 결정](../../history/product-planning/mvp/decisions/b6-media-upload-policy-2026-10-12.md)을 따른다. 화면은 `design/handoff/interactions/{screens,motion}.md`와 해당 L/D 보드다.

범위 밖: C9 후보 이동/삭제·카테고리/목적 삭제, C10 중복 비교(DUP-01/02, `duplicateCandidates`는 읽지 않음), C11 archive, 실제 Firebase/인증 연결("인증 연결" 단계), 서버 변경.

### API 번호 정정

C7 설계·기록에 ITEM 번호가 섞여 적혀 있었다(예: "ITEM-07 검토"). 서버 계약 기준으로 **ITEM-04 편집 · ITEM-05 삭제 · ITEM-06 재분석 · ITEM-07 직접 보완 · ITEM-08 검토 결정**이다. C8 문서·코드는 이 번호를 쓴다.

## 사용자 답변 (2026-10-27)

1. **분류·목적 확인 카드의 `변경`은 카드 초안이다.** 카테고리·목적을 바꾸면 카드 표시만 바뀌고, 확정·보류 때 ITEM-08 body에 `categoryId`·`purposeId`를 함께 보낸다(목적 해제는 `purposeId: null`). 즉시 ITEM-04로 저장하지 않는다.
2. **던지기 저장 실패는 카드 복귀다.** 확정·보류는 모션과 함께 바로 다음 카드로 넘어가고 저장은 뒤에서 진행한다. 실패하면 그 카드를 큐 맨 앞에 다시 올리고 짧은 안내를 보인다. 끝 요약 `확정 n · 보류 n`은 성공만 센다. 409면 ITEM-03으로 최신 상품을 다시 읽어 아직 검토 대상이면 최신 값으로 다시 보이고(초안은 유지), 이미 처리됐으면 조용히 뺀다.
3. **편집 409는 최신 값 위에 내 수정을 유지한다.** 최신 상품을 다시 읽고 사용자가 바꾼 칸만 초안으로 남긴 채 "다른 곳에서 바뀐 내용을 불러왔어요. 확인한 뒤 다시 저장해 주세요"를 보인다. 저장을 다시 누르면 새 version으로 보낸다.
4. **`고른 사진 빼기`를 둔다.** 사용자 사진(이미지 출처 USER)이 있을 때만 `사진 변경`이 선택지(사진 보관함에서 고르기 / 고른 사진 빼기)를 연다. 빼기는 `mediaId: null`이며 저장 뒤 분석 이미지로 돌아가거나 이미지 없음이 된다.

## 확정 계약 확인

- **명령 선택:** 정보 보완 화면(상세 INCOMPLETE·정보 보완 연속 처리)의 저장은 `MANUAL_COMPLETE`가 허용되면 ITEM-07, 아니면 ITEM-04(이름·category)다(B7 결정 5). 일반 편집은 ITEM-04다. ITEM-07은 이름·category 필수이며 저장 뒤 재분석·검토·보완 대상이 아니다.
- **바뀐 필드만 보낸다.** 저장값과 같은 필드는 생략한다(이름·브랜드 규칙은 바뀐 값만 검사하므로 긴 추출명도 그대로 저장 가능). 브랜드 지우기는 `null`, 이름은 비울 수 없다. category는 null 불가. ITEM-07의 이름·category는 같은 값도 보낸다(계약상 필수).
- **입력 규칙:** 이름·브랜드 1~200 code point, 한 줄(줄바꿈·탭·제어·방향 제어 문자 거절), 공백만은 빈 값. 클라이언트가 같은 규칙으로 미리 막고, 서버 422 `details.fields`도 칸에 표시한다.
- **version:** ITEM-04/07/08은 화면이 가진 `item.version`을 `expectedVersion`으로 보낸다. ITEM-05는 version이 없고 204(이미 삭제도 204). ITEM-06은 `Idempotency-Key`(사용자 한 번의 재분석 동작마다 새 UUID, 같은 동작의 재시도는 같은 key)이며 replay 200도 성공이다.
- **deletionImpact:** 단일 상품 응답(ITEM-03·04·06·07·08)에만 있다. 삭제 확인창은 이 값으로 목적 이름·남는 후보 수를 보인다. 목록 카드에는 없으므로 확인창을 열 때 상세에 값이 없으면 ITEM-03을 먼저 읽는다. `purpose: null`이면 목적 영향 줄을 숨긴다. `remainingCount == 0`이면 "마지막 후보를 지워도 목적은 남아요"를 강조한다.
- **사진(B6):** 앱이 회전 적용·긴 변 2048px JPEG로 다시 인코딩하고, KMP가 APP0/APP2(ICC)/APP14 외 segment·COM·첫 EOI 뒤 byte를 지운 뒤 서버 규칙(SOF0/1/2, 8bit, component 1·3, SOS ≤ 64, 1~5,242,880 byte, 변 ≤ 2048)으로 검사하고 치수를 SOF에서 읽는다. MEDIA-01(`byteSize`·`width`·`height` = 정리한 byte) → signed PUT(받은 headers 그대로, 인증 헤더 없음) → MEDIA-02 → ITEM-04/07에 `mediaId`. 재시도: MEDIA-01 503 `MEDIA_STORAGE_UNAVAILABLE`은 같은 key, 410·422 `MEDIA_INVALID_IMAGE`는 새 key로 처음부터(한 번), completion 409 `MEDIA_OBJECT_MISSING`은 PUT 뒤 다시, 503 `MEDIA_BUSY`는 `Retry-After` 뒤 다시(각 최대 2회), 429는 `Retry-After` 안내로 실패.
- **미참조 사진:** 업로드했지만 저장하지 않은(취소·실패·계정 변경) READY media와 교체·해제된 media는 서버 OPS-01이 24시간 뒤 정리한다. 클라이언트는 삭제 API를 부르지 않는다(없음).
- **표시 URL:** `imageMediaId`가 있으면 이미지 cache key는 `media:{imageMediaId}`, 없으면 `imageUrl`이다(`ProductSnapshot.imageKey`). `imageMediaId`가 있는데 `imageUrl`이 null이면 placeholder이고 다음 조회에서 다시 얻는다. C5 사진 handoff는 지금처럼 URL에 묶어 둔다(URL이 바뀌면 handoff를 버리고 일반 로드).
- **갱신:** 변경 결과는 저장 응답으로 즉시 반영한다. polling은 없다. 다른 화면에는 같은 runtime의 변경 알림(아래)으로 전파한다.

## 구현 판단 (사용자 결정 아님, 검토 가능)

- **사진 업로드 시점:** 사진을 고르는 즉시 인코딩·업로드를 시작하고 미리보기는 기기 이미지로 보인다. 업로드 중에는 저장 버튼이 업로드 끝을 기다린다(진행 표시). 업로드 실패는 사진 칸에 "사진을 올리지 못했어요" + `다시 시도`·`되돌리기`(고르기 전 사진 상태)를 보이고, 그 상태로 저장을 누르면 저장하지 않고 같은 안내를 다시 보인다. 취소하면 업로드 결과를 버린다(서버가 정리).
- **변경 전파(`ItemChanges`):** mutation repository decorator가 성공 결과를 로컬 캐시에 upsert(삭제는 제거)하고 runtime 내부 `SharedFlow<ItemChange>`(`Updated(item)` / `Deleted(id)`, 세션 snapshot 포함)를 발행한다. 카테고리 목록·목적 상세는 메모리 window에서 카드를 교체·제거하거나(범위를 벗어나면 제거, 범위 안으로 들어오면 정렬 위치가 현재 window 안일 때만 삽입), 목적 상세 머리(후보 수)·홈 요약·목적 탭 요약은 변경 알림마다 한 번 다시 읽는다(여러 알림은 합친다). 사용자 변경에 따른 한 번의 읽기이며 주기 조회가 아니다.
- **연속 처리 수:** `total = 처리(성공·건너뜀) + 현재부터 남은 수`. 실패로 돌아온 카드는 남은 수에 다시 들어간다. 정보 보완 요약은 `저장 n · 건너뜀 n`, 다시 분석한 상품이 있으면 `· 다시 분석 n`을 더한다(보드에 없는 경우의 표시). 다시 분석한 상품은 PROCESSING이 되어 그룹에서 빠지므로 다음 카드로 넘어간다.
- **정보 보완 저장은 기다린다:** `저장하고 다음`은 결과를 기다린 뒤 넘긴다(입력 오류를 그 카드에 보여야 하므로). 저장 중 버튼은 진행 표시·잠금이다.
- **편집 진입 규칙:** ⋯ 메뉴는 ACTIVE·비PROCESSING이면 `편집`(EDIT 허용 시)·`삭제`, PROCESSING이면 `삭제`만이다(allowedActions 기준). 정보 보완 상품의 보기 화면(FProductFill)에서 빈 칸·사진 칸을 누르면 같은 화면이 편집 상태(FProductFillEdit)가 된다. `다시 분석`은 REANALYZE가 허용될 때만 보인다.
- **목적 시트:** PUR-01 SELECT(limit 30, cursor 이어 읽기)로 목록을 받고, 항목을 누르면 바로 선택·닫힘, `목적 연결 해제`는 미지정, `+ 새 목적 만들기`는 C6 목적 만들기 폼(PUR-02)을 시트 안에서 열고 만든 목적을 바로 고른다. 편집을 취소해도 만든 목적·카테고리는 남는다(B3/B7 결정).
- **계정 변경·늦은 응답:** 모든 명령은 요청 시점 session snapshot으로 보내고(Remote transport가 보내기 전 비교, Fake는 snapshot 비교), 결과는 그 snapshot의 `withCurrent` 안에서만 게시한다. 계정이 바뀌면 초안·업로드·명령을 버리고 화면은 C4처럼 닫힌다. 같은 화면의 새 요청이 이전 요청을 대체하면 늦게 온 이전 응답은 버린다.
- **오프라인·취소:** NETWORK/TIMEOUT은 초안을 유지하고 다시 시도하게 한다. 화면을 닫으면 진행 중 명령의 결과 게시는 취소되지만 이미 서버에 도달한 변경은 다음 조회에서 보인다. 재분석은 같은 동작의 재시도에 같은 key를 써서 이중 시작을 막는다.

## KMP 공개 면

- 모델: `ProductSnapshot.imageMediaId`·`imageKey`, `WishlistItem.deletionImpact: DeletionImpact?`(`purpose: PurposeImpact?`), `PurposeOption(id,name,colorKey,iconKey,version)`, `MediaAsset`, `ReviewDecision`(public).
- 명령 값: `Change<T>`(`Keep`/`Set(value)`/`Clear`), `ItemEdit(name, brand, categoryId, purposeId, mediaId)`, `ManualCompletion(name, categoryId, brand, purposeId, mediaId)`, `ReviewCommand(decision, categoryId: Change, purposeId: Change)`.
- 저장소: `ItemMutationRepository`(edit·delete·reanalyze·completeManually·decideReview; Kotlin-internal snapshot 변형), `MediaRepository`(createUploadIntent·complete), `MediaObjectStore`(signed PUT), `PurposeRepository.options()`(PUR-01 SELECT). API별 routed·gated·unavailable, Fake·Remote·cache decorator.
- 도메인: `JpegPhoto.prepare(bytes): ClientResult<PreparedPhoto>`(정리·검사·치수), `ItemDraft`·`ItemDraftRules`(dirty·검사·명령 선택·409 rebase), `PhotoUploader`(MEDIA 재시도 규칙).
- Presenter: `ItemDetailPresenter` 확장(편집 초안·저장·409·삭제 확인·재분석·사진), `PurposePickerPresenter`(신규), `HomeFlowPresenter` 확장(review `confirm()/defer()`·카드 초안 `changeCategory/changePurpose`, fill 초안·`save()`·`reanalyze()`·`skip()`, 요약 수, 실패 안내), 목록·홈·목적 Presenter의 `ItemChanges` 소비.
- 플랫폼 입력: 플랫폼이 고른 사진을 JPEG byte로 만들어 `PhotoBytes`(iOS는 `NSData` 변환 helper)로 넘긴다.
- runtime: DEBUG ITEM-04~08·MEDIA-01/02 FAKE, RELEASE UNAVAILABLE. Remote는 MockEngine 테스트에서만 조립한다. DEBUG Fake media는 `https://media.wishlist.invalid/…` URL이고 플랫폼 DEBUG 이미지 host가 Fake에 보관한 byte로 응답한다.

## 플랫폼

- 상품 상세: ⋯ 메뉴(편집·삭제 / 분석 중은 삭제만), 그 자리 편집(FProductEdit: 브랜드·이름 밑줄 입력, `사진 변경`, 카테고리·목적 줄, 취소·저장), 정보 보완 보기·편집(FProductFill/FillEdit: 점선 사진 칸 `사진 추가 · 선택`, 안내 카드와 `다시 분석`, 점선 줄, 이름 입력), 변경 버리기 확인, 삭제 확인창(목적 영향·`?` 도움말 펼침), 목적 시트(FProductPurposeSheet), 카테고리 시트(C5 FProductCategoryPicker/Create), 사진 선택(Android Photo Picker, iOS PhotosPicker)·인코딩·업로드 상태, 저장 진행·오류·409 안내, 삭제 뒤 닫기.
- 분류·목적 확인: 확정·보류 실제 저장, `변경` → 카테고리 시트·목적 시트로 카드 초안, 실패 복귀 안내, 요약 `확정 n · 보류 n`. C7 임시 안내 줄 제거.
- 정보 보완: 사진·이름·카테고리 입력 활성, `저장하고 다음`, `다시 분석하기`, 입력 오류 표시, 요약.
- 이미지 로더는 `imageKey`를 cache key로 쓴다. C5 사진 전환·C7 window/anchor 동작은 바꾸지 않는다.
- 모든 문자열은 두 플랫폼 리소스, 라이트·다크 스크린샷을 보드와 비교한다.

## 검증

Fake·MockEngine 공통 계약(ITEM-04~08 성공·필드 생략/null·같은 값 무변경·검토 자동 확정·상태별 409·VERSION 409 currentVersion·422 fields·404·429 Retry-After·재분석 replay, MEDIA-01/02 201/200 replay·410·422 reason·409 object missing·503, PUR-01 SELECT), JPEG 정리·검사 단위 테스트, Presenter(편집 dirty·저장·409 rebase·삭제 확인·재분석 key 재사용·업로드 재시도·계정 전환 중 늦은 응답·close, 연속 처리 확정/보류 낙관 처리·실패 복귀·409 재조회·초안 전송·보완 저장 실패 유지·요약 수), 목록 전파. Android unit/build/lint, iOS XCTest/build, 두 플랫폼 L/D 스크린샷과 409·실패·오프라인 경로 확인. MockEngine은 클라이언트 wire 검증이며 실서버 검증이 아니다. 실서버·Firebase·실기기는 "인증 연결"/C12로 남긴다.
