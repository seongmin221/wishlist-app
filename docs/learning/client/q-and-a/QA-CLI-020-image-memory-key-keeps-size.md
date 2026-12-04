# QA-CLI-020: 상품 사진의 cache key를 `imageKey`로 바꾸면 메모리 key도 바꿔야 하는가?

> 확인 날짜: 2026-10-27 · C8 Task 5a 리뷰 I1 · 구현: Android `ProductPhoto.kt`의 `withCacheKey`, iOS `RemoteImageLoader.image(...cacheKey:)` · 기록: [C8 구현 기록](../../../history/architecture/client/c8-item-mutations-implementation-2026-10-27.md)

**질문:** 사용자 사진은 서명 URL이 바뀌어도 같은 사진이다. 그러면 Coil의 memory key와 disk key를 모두 `product.imageKey`(`media:{id}`)로 두면 되지 않나?

**답변:** disk key만 `imageKey`로 두고 memory key는 Coil 기본값(URL + 요청 크기)을 유지해야 한다.

- **disk key는 바이트의 이름이다.** 서명 URL이 갱신되어도 같은 media면 같은 바이트를 읽는다. 크기와 무관하므로 `imageKey`가 맞다.
- **memory key는 디코드된 bitmap의 이름이다.** 디코드 결과는 요청 크기에 묶인다. 카드(EXACT 열 폭), 상세, 92dp 미리보기, 44dp 삭제 썸네일은 같은 사진이어도 bitmap 크기가 다르다. memory key에서 크기를 빼면 작은 bitmap이 큰 요청에 쓰이거나 C5 카드→상세 전환이 쓰는 `placeholderMemoryCacheKey`(카드 요청 key, [QA-CLI-019](QA-CLI-019-shared-photo-transition-handoff.md))가 맞지 않아 전환 중 사진이 비거나 깜빡인다.
- C8 첫 구현은 `memoryCacheKey(imageKey)`로 크기를 잃어 C5 카드 메모리 경로가 깨졌고(리뷰 I1), `diskCacheKey(imageKey)`만 두도록 고쳤다. 같은 시드로 C8 이전 빌드와 비교해 카드→상세→뒤로 프레임 순서가 같음을 확인했다.
- iOS 로더는 메모리 항목 이름을 `cacheKey ?? url`로 지으며 칸 픽셀 크기·채우기 방식이 이름에 이어 붙는다. 그래서 같은 문제가 생기지 않는다.
