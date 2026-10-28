# Client Q&A Index

이 폴더는 세션에서 나온 비자명한 클라이언트 질문과 짧은 답변을 기록한다. 실제 웹뷰 제품 동작은 [상품 확인과 편집](../../../product/inspect-and-edit-a-product.md)을 따르며, `docs/history/`는 당시 결정 근거를 보존한다.

| ID | 질문 | 문서 |
| --- | --- | --- |
| QA-CLI-001 | 웹뷰의 새 창, 외부 앱 이동과 복귀는 무엇인가? | [QA-CLI-001](QA-CLI-001-webview-navigation.md) |
| QA-CLI-002 | 공유 직후 원래 앱 위에 저장 확인 카드를 띄우고 앱 열기 버튼을 둘 수 있는가? | [QA-CLI-002](QA-CLI-002-share-receipt-feedback.md) |
| QA-CLI-003 | CLI 빌드는 성공했는데 Studio에서 AGP 호환 오류가 나는 이유는 무엇인가? | [QA-CLI-003](QA-CLI-003-android-studio-agp-compatibility.md) |
| QA-CLI-004 | 시트·확인창을 시스템 컴포넌트 대신 직접 그리는 이유는? | [QA-CLI-004](QA-CLI-004-custom-overlay.md) |
| QA-CLI-005 | Compose 한 줄 글자의 줄 높이가 줄지 않는 이유와 Android 14 글자 배율은? | [QA-CLI-005](QA-CLI-005-line-height-and-font-scale.md) |
| QA-CLI-006 | SwiftUI에서 가려진 화면을 VoiceOver에서 빼는 방법은? | [QA-CLI-006](QA-CLI-006-swiftui-accessibility-hiding.md) |
| QA-CLI-007 | 가장자리 끌어 뒤로를 window 수준 UIKit pan으로 만든 이유는? | [QA-CLI-007](QA-CLI-007-swiftui-gesture-vs-scrollview.md) |
| QA-CLI-008 | SwiftUI에서 글꼴보다 작은 줄 높이를 여러 줄에 주는 방법은(공개 API만)? | [QA-CLI-008](QA-CLI-008-swiftui-line-height-below-font.md) |
| QA-CLI-009 | SKIE는 Kotlin 2.3.21을 지원하는가? | [QA-CLI-009](QA-CLI-009-skie-kotlin-compatibility.md) |
| QA-CLI-010 | Ktor redirect 차단을 MockEngine만으로 확인할 수 있는가? | [QA-CLI-010](QA-CLI-010-ktor-native-redirects.md) |
| QA-CLI-011 | ObjCName을 붙였는데 Swift getter 이름이 바뀌지 않는 이유는? | [QA-CLI-011](QA-CLI-011-objc-property-name.md) |
| QA-CLI-012 | iOS는 공유만으로 분석이 시작되지 않는가, C안의 개발자 팀 설정은 복잡한가? | [QA-CLI-012](QA-CLI-012-ios-share-starts-analysis.md) |
| QA-CLI-013 | lifecycle-viewmodel-compose 없이 화면마다 Presenter owner 수명을 주는 방법은? | [QA-CLI-013](QA-CLI-013-android-per-entry-viewmodel-store.md) |
| QA-CLI-014 | 로컬 대기 화면은 계정을 떠난 뒤 왜 아무것도 판정하지 않는가? | [QA-CLI-014](QA-CLI-014-local-presenter-sticky-skip.md) |
| QA-CLI-015 | 원본 링크 웹뷰는 웹 페이지가 앱을 마음대로 움직이지 못하게 무엇을 막는가? | [QA-CLI-015](QA-CLI-015-webview-security.md) |
| QA-CLI-016 | 카테고리 만들기 응답을 잃으면 다시 눌러도 하나만 생기는가? | [QA-CLI-016](QA-CLI-016-category-create-idempotency.md) |
| QA-CLI-017 | 카테고리 이름 "최대 40자"는 무엇을 세고, 한글 입력 중에는 어떻게 자르는가? | [QA-CLI-017](QA-CLI-017-code-point-input-limit.md) |
| QA-CLI-018 | 카드를 끌 때 회전 중심(50%, 90%)이 SwiftUI에서만 어긋난 이유는? | [QA-CLI-018](QA-CLI-018-card-rotation-pivot-order.md) |
| QA-CLI-019 | 카드 사진이 상세로 커지는 동안 사진이 비지 않게 하려면 무엇이 필요한가? | [QA-CLI-019](QA-CLI-019-shared-photo-transition-handoff.md) |
| QA-CLI-020 | 상품 사진 cache key를 `imageKey`로 바꿀 때 메모리 key도 바꿔야 하는가? | [QA-CLI-020](QA-CLI-020-image-memory-key-keeps-size.md) |
| QA-CLI-021 | 사진 signed PUT이 412를 받으면 왜 업로드됨으로 보고, 다른 오류는 어떻게 재시도하는가? | [QA-CLI-021](QA-CLI-021-signed-put-412-is-uploaded.md) |
