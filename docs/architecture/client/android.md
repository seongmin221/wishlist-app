# Android 구조

> 상태: **확정** — Kotlin + Jetpack Compose + `ACTION_SEND` 기반 Share Receiver

## 역할

- Jetpack Compose로 화면과 navigation을 구성한다.
- 상품 링크 웹뷰를 Compose navigation 안에서 열고, 공통 웹뷰 탐색·외부 앱·쿠키 정책을 구현한다.
- `ACTION_SEND` intent에서 `text/plain` 형태의 URL을 읽는다.
- intent 수신 후 URL을 검증·정규화하고 KMP 저장 UseCase로 연결한다.

## 주의점

- 앱이 실행 중이 아닐 때도 intent가 들어올 수 있으므로 navigation과 pending URL 복구를 설계한다.
- URL이 아닌 공유 텍스트와 여러 URL이 포함된 텍스트의 MVP 처리 방침을 명확히 한다.
- UI layer가 네트워크·추출 상태를 직접 다루지 않게 한다.
- 시스템 뒤로 가기는 웹페이지 방문 기록을 먼저 처리하고, 기록이 없을 때 웹뷰 화면을 닫는다.

## 탭 셸과 화면 이동 (C1)

- Navigation Compose를 쓰지 않는다. `navigation/WLNavigator`가 탭별 독립 스택과 현재 탭·전환을 Compose snapshot 상태로 가지고(단위 테스트 대상), `WLNavHost`가 그린다. 스크롤 요청만 SharedFlow 이벤트다. 탭 값의 Flow 수집 지연과 전환 상태가 한 프레임 어긋나지 않는다. 모션 원본은 [motion.md](../../../design/handoff/interactions/motion.md) 2·3절이다.
- `WLRoute` 인터페이스의 `showsTabBar`·`pushStyle`은 feature가 정한다. 라우터는 데모 경로나 id 앞머리를 해석하지 않고, 앱의 route renderer가 구체적인 feature 화면을 고른다.
- 전환 중 입력: `push`·`pop`·`selectTab`은 전환을 시작하고, 화면이 모션을 끝내면 `finishTransition()`을 부른다. 그동안 들어온 이동·탭·뒤로는 무시한다. 뒤로는 시스템에 넘기지 않고 받아서 버린다.
- 탭 전환은 `AnimatedContent` 페이드 스루, 탭 상태는 `SaveableStateHolder`(탭 → 스택 칸 순서로 두 겹)로 유지한다. 현재 탭을 다시 누르면 `scrollToTopRequests`로 맨 위 스크롤을 요청한다.
- 화면 이동은 `SharedTransitionLayout` + 탭마다 `SeekableTransitionState`를 쓰는 `AnimatedContent`다. 사진 이동은 `sharedElement`(`wlSharedPhoto`)이고, 사진 없는 이동(`WLPushStyle.Slide`)은 위 칸이 W → 0, 아래 칸이 0 → −0.25W로 움직이는 가로 밀기다(360/300 `emphasized`, 페이드·그림자 없음). 끌어서 뒤로 중에는 선형 시간표로 위치가 진행값과 같고, 놓은 뒤 남은 구간도 그 시간표로 끝난다. 탭 바는 화면 내용 위에 따로 그려 밀리지 않으며, 두 화면이 모두 탭 바를 보이면 고정이다.
- 뒤로는 `PredictiveBackHandler` 하나로 처리한다. 끄는 동안 pop 전환을 진행값으로 되감고, 놓을 때 50% 이상이거나 빠르게 놓았으면(진행 속도 초당 1.5 이상, 구현 기본값) 확정, 아니면 되돌린다. 진행값 없이 끝나는 뒤로(API 33 미만, 3버튼 내비게이션, 화면의 뒤로 버튼)는 같은 pop 전환을 처음부터 재생한다. overlay가 떠 있는 동안에는 꺼진다(overlay의 `BackHandler`만 받는다).
- `MainActivity`는 `windowSoftInputMode="adjustResize"`(키보드는 `imePadding`으로만 피한다. 기본 pan이면 창이 한 번 더 밀린다)이고 `configChanges="uiMode"`로 테마가 바뀌어도 다시 만들지 않는다. 색은 `isSystemInDarkTheme()`로 바로 바뀌고 탭 스택·열린 시트가 유지된다. 글자 크기·회전 변경은 Activity를 다시 만들지만 navigator의 탭·스택·entry id·nextId를 저장해 복원한다. UI 람다를 보유한 열린 overlay는 초기화된다.
- 탭 바 글자는 글자 크기 배율을 1.3까지만 따른다(칸 폭 안에 "카테고리"를 넣기 위해서).
- 데모 화면과 경로는 `src/debug/kotlin/…/feature/demo`에 있다. `ui/AppRoute`와 `AppRouteCodec`은 main의 단일 진입점이다. variant별 `VariantRoutes`가 데모 renderer·codec만 제공하며 release에는 데모가 없다. 실제 기능은 main dispatcher·codec에 한 번만 추가한다.
- `LocalOverlayHostState`·`LocalWLNavigator`는 host가 없으면 오류로 실패한다. 기본 임시 저장소나 nullable 호출로 잘못된 계층을 숨기지 않는다.

- 앱 루트가 `rememberWLNavigator(AppRouteCodec)`를 소유하고 `OverlayHost` 바깥에서 CompositionLocal로 제공한다. 시트·메뉴·확인창도 같은 navigator를 읽는다.
- `WLRouteCodec`은 feature route를 저장 가능한 문자열 목록으로 변환한다. saver는 현재 탭·스택·칸 식별자·sourceKey·nextId를 저장하며 진행 중 전환은 복원 시 완료 상태로 정리한다. `SaveableStateHolder`의 정리 대상 칸 목록도 저장해 pop된 칸의 상태를 제거한다. 실제 기능을 추가할 때 codec 복원 계약을 함께 구현한다.
- 입력은 부모 문자열 callback을 거치지 않는 단일 `TextFieldState`다. 조합 중에는 보존하고 commit 뒤 grapheme 제한을 적용한다. API 26 ICU·실기기 한글 IME 확인은 [C3 확인 목록](c3-performance-checks.md)에 있다.

## 공유 runtime 연결 (C2)

- `WishlistApplication`(manifest `android:name`)이 프로세스당 `SharedRuntime` 하나를 소유한다. `SharedRuntimeFactory.create(context, bindings, remote)`에 `AppRuntimeConfig.bindings(BuildConfig.DEBUG)`와 `remote = null`을 넘긴다. DEBUG는 ITEM-01·03 FAKE와 나머지 UNAVAILABLE, RELEASE는 37개 모두 UNAVAILABLE이다.
- 조립 직후 variant별 `di/VariantStartup`을 부른다. debug는 `di/DebugSessionBootstrap`으로 `startDebugSession()`을 호출하고, release는 아무것도 하지 않는다(release APK dex에 `DebugSessionBootstrap` 없음). `VariantRoutes`와 같은 debug/release source set 방식이다.
- debug `MainActivity`는 새로 만들어질 때(`savedInstanceState == null`) `VariantStartup.onMainLaunch`로 launch intent의 시연 extra를 `di/DebugLaunchHooks`에 넘긴다: `--el wl.fake.delayItem01 <ms>`(다음 Fake ITEM-01 지연), `--ei wl.fake.pendingCount <N>`(미귀속 대기 N개 생성). release의 `onMainLaunch`는 아무것도 하지 않는다. hook은 cold start에서만 적용된다: 이미 떠 있는 `MainActivity`에 보낸 intent와 재생성(저장 상태 있음)은 extra를 읽지 않으므로, `-S`로 앱을 먼저 강제 종료하고 띄운다.
  ```
  adb shell am start -S -n app.wishlist.android/.MainActivity --el wl.fake.delayItem01 5000
  adb shell am start -S -n app.wishlist.android/.MainActivity --ei wl.fake.pendingCount 100
  ```
- Robolectric이 없어 Application은 JVM에서 실행하지 않는다. `testDebug`/`testRelease`의 `AppRuntimeConfig*Test`가 각 variant가 넘기는 mode·37개 map을 순수 함수로 검증하고, runtime 동작은 shared commonTest가 검증한다.
- `feature/detail/ItemDetailPresenterOwner`는 `ItemDetailPresenter` 하나의 수명 소유자인 `ViewModel`이다(UI 없음). `factory(runtime)`가 `runtime.itemDetailPresenter()`로 Presenter를 만들고, 구성 변경 동안 유지하며 `onCleared()`에서 `close()`한다. `state`는 Presenter의 thread-safe StateFlow 그대로이고 repository 작업은 runtime의 background dispatcher에서 실행되므로 C4 화면은 main에서 수집만 한다. activity-compose가 가져오는 lifecycle-viewmodel(2.9.4)을 쓰며 catalog 항목은 추가하지 않았다. JVM 테스트 `ItemDetailPresenterOwnerTest`가 `ViewModelStore.clear()`로 Presenter 종료(진행 요청 취소·이후 intent 무시)를 Robolectric 없이 검증한다.

## 공유 수신·로그인·홈·설정 (C3)

> 2026-10-07 C3 Task 5·7. 공유 수신 방식은 [ADR-030](../../history/architecture/client/ADR-030-share-receipt-mode.md)(C3-D1): Android 공유 Activity는 앱과 같은 프로세스의 `SharedRuntime`으로 받아 즉시 로컬 저장하고, 로그인·온라인이면 바로 전송을 요청한다. 전송·재전송·오류 분류는 KMP `SubmissionCoordinator`가 맡고 Android는 신호만 준다([KMP 구조](kmp.md#공유-수신전송-조정기submissioncoordinator)).

- **화면 위치(C3-D10: 모듈은 나누지 않는다):** `feature/login/LoginScreen`(FLogin, `LoginMode.FirstRun`·`Pushed`), `feature/home/{HomeScreen,HomeLoggedOutContent,HomeLoggedInContent,HomeRowText}`(FHomeLoggedOut, FHome의 "분류 중" 카드만 — C3-D3), `feature/settings/SettingsScreen`(FSettings 4상태), `share/{ShareReceiverActivity,ShareCard,ShareIntentText}`, `platform/{NetworkSignals,ForegroundSignals,WebViewDataCleaner}`. feature 폴더 경계와 "feature는 `finishTransition`을 호출하지 않는다" 규칙을 유지하고 C5 카테고리 feature 때 모듈 분리를 다시 본다.
- **route:** `ui/AppRoutes.kt`의 `SettingsRoute`·`LoginRoute`(가로 밀기, 탭 바 없음)와 `ProductionRouteCodec`(`["settings"]`·`["login"]`)를 `AppRouteCodec`이 variant codec보다 먼저 쓴다. `AppRoute`가 홈 탭 첫 화면·설정·로그인을 debug·release 공통으로 그리고, 나머지(카테고리·목적 데모)는 `VariantRoutes`에 맡긴다.
- **Presenter owner:** `AccountPresenterOwner`(`feature/session`)·`HomePresenterOwner`는 `MainActivity`의 ViewModelStore에 둔다(로그인 상태는 앱 전체가, 홈 목록은 스택에서 빠지지 않는 홈 탭 첫 화면이 쓴다). `WishlistApp(account, home)`이 `LocalAccountOwner`·`LocalHomeOwner`로 제공한다. viewmodel-compose가 의존성에 없어 Compose `viewModel()` 대신 Activity에서 `ViewModelProvider`로 만든다. Presenter 생성자가 `:shared` internal이라 `AccountPresenterOwnerTest`는 reflection으로 Presenter를 만들어 `ViewModelStore.clear()` 뒤 intent가 무시되는지 본다.
- **첫 실행 로그인:** `WishlistApp`이 `OverlayHost`+탭 셸 위에 전체 화면 레이어로 그린다(`showFirstRunLogin`일 때만, 탭 바 없음, 아래 층은 입력·접근성에서 가림). 사라짐은 opacity 260 `accelerate`(구현 기본값). 홈 로그인 카드·설정 "로그인"은 같은 화면을 `LoginRoute`로 push하고, 로그인 전 → 로그인으로 바뀌면 전환이 끝난 뒤 pop한다. 로그인 중(`signingIn`)에는 로그인·로그아웃 버튼을 막고, `AccountState.error`는 C3에서 보여 주지 않는다(RELEASE는 인증이 없어 버튼이 아무 일도 하지 않는다).
- **홈:** `HomeState.Loading`은 머리만 그린다(계정 전환 중 이전 계정 줄이 비치지 않게). 로그인 뒤는 material3 1.4.0 `PullToRefreshBox`로 `HomePresenter.refresh()`. 줄 key(`local-…` → `item-…`)는 Compose `key`로만 쓴다. 머리 보조 줄은 로그인 전 "로그인 전", 로그인 뒤 "할 일 N개"(N = 분류 중 줄 수, Ruling 13). "원본"(`Intent.ACTION_VIEW`, C3-D5 a)은 로그인 전 분석 대기 줄에만 있고 로그인 뒤 분류 중 줄에는 오른쪽 동작이 없다(Ruling 15: 보드의 삭제는 C4/C8). 문구 매핑(`RelativeTime`·`RowStatus` → 문구 표 키)은 `HomeRowText`가 순수 함수로 갖고 JVM 테스트로 전수 검증한다.
- **설정:** 로그아웃(먹색)·웹뷰 데이터 삭제(빨강)는 `WLConfirmDialog`. 웹뷰 삭제는 `CookieManager.removeAllCookies`(끝나면 `flush`)·`WebStorage.deleteAllData`·`WebView.clearCache(true)` 후 `destroy`(main thread)이고 "방금 삭제했어요"는 화면 수명(`rememberSaveable`) 동안만이다. 버전은 `BuildConfig.VERSION_NAME`, 오픈소스 라이선스 줄은 C12까지 숨긴다.
- **공유 Activity:** `ShareReceiverActivity`(exported, `excludeFromRecents`, `noHistory`, `taskAffinity=""`, `Theme.Wishlist.ShareCard` 투명·dim 없음·창 애니메이션 없음). `ShareIntentText`가 `EXTRA_TEXT` 우선, 없으면 `EXTRA_SUBJECT`, 둘 다 있고 글에 링크가 없으면 `"$subject $text"`를 넘기고 링크 추출·검증은 KMP parser가 한다. 저장은 Activity·ViewModel이 아니라 `WishlistApplication.appScope`에서 돈다(카드를 일찍 벗어나거나 `noHistory`로 닫혀도 저장이 취소되지 않음). `ShareReceiveModel`(ViewModel)이 그 결과를 들고 있어 구성 변경에도 한 번만 받는다. 프로세스 종료 뒤 복원(`savedInstanceState != null`인데 ViewModelStore가 남지 않음)이면 다시 받지 않고 바로 닫는다(죽은 인스턴스가 이미 저장했으므로 새 key의 중복 줄을 막는다, `ShareLaunch.shouldReceive`). 카드 종류가 정해진 뒤에만 340 `standard`로 올리고 1500 유지, 260 `accelerate`로 내린 뒤 `finish()`(API 34+ `overrideActivityTransition`, 아래는 `overridePendingTransition(0, 0)`). 카드는 아래 40(내비게이션 막대가 높으면 그 위 16)·좌우 16, 이동 거리는 140과 "카드 + 아래 여백" 중 큰 값.
- **늦은 저장의 파일 inbox(3차 리뷰, 사용자 확정):** 공유 Activity의 `receiveShared`가 1500ms 안에 저장하지 못하면(콜드 스타트·저장 실패) `ShareInbox`(`filesDir/share-inbox`, `<key>.tmp`를 쓰고 fsync한 뒤 `<key>.share`로 이름 변경, 줄: 형식 `1`·key·sharedAt·URL)에 미귀속 record로 쓰고 `DEFERRED` 카드("위시리스트에 저장했어요 / 앱을 열면 정보를 가져와요")를 보인다. `WishlistApplication.importShareInbox()`가 그 직후와 매 프로세스 시작 때 `importInbox`(ready 무기한 대기)로 가져와 deletable만 지우고 flush를 요청한다. 깨진 `.share`는 지우고, 죽은 프로세스가 남긴 `.tmp`는 불완전할 수 있어 60초 뒤 지운다(`ShareInboxTest`). 홈 화면은 composition에 있는 동안 1분마다 `HomePresenterOwner.tick()`을 부른다(Activity가 멈춰도 composition은 남아 계속 돈다. 비용은 1분에 StateFlow 갱신 한 번이고, lifecycle-runtime-compose가 선언된 의존성이 아니라 lifecycle로 막지 않았다).
- **신호(전송은 KMP coordinator가 single-flight로 합친다):** `ForegroundSignals`(ActivityLifecycleCallbacks로 시작된 Activity 수 0 → 1, 공유 Activity·구성 변경 제외 — lifecycle-process는 선언된 의존성이 아니라 쓰지 않는다)의 전이마다 `refresh()`(iOS와 같은 순간, PR #12 리뷰에서 Application 시작 때의 별도 refresh를 없애 cold start refresh가 두 번 돌지 않는다. 공유 카드만 띄운 프로세스는 refresh하지 않는다). 전이 판단은 Android 타입 없는 `ForegroundTransitions`로 나눠 `ForegroundTransitionsTest`(JVM)로 검증한다. `NetworkSignals`(`registerDefaultNetworkCallback`, 기본 네트워크가 INTERNET+VALIDATED가 아니었다가 되는 전이, 시작 때 기준값을 읽어 온라인 시작은 복구로 세지 않음)에서 `requestFlush()`. 공유 카드의 온라인/오프라인은 `NetworkSignals.isOnline`(active network INTERNET+VALIDATED). `ACCESS_NETWORK_STATE` 권한.
- **카드 종류(C3-D9):** 공유한 순간 상태로 정한다. 로그인 전 LOCAL("이 기기에 저장했어요 / 로그인하면 정보를 가져와요"), 로그인+온라인 SAVED("위시리스트에 저장했어요 / 정보를 가져오는 중이에요"), 로그인+오프라인 OFFLINE("이 기기에 저장했어요 / 다음에 앱을 열면 보내요"), 링크 없음·2048자 초과 INVALID, 1500ms 안에 저장하지 못해 파일 inbox에 남긴 DEFERRED("위시리스트에 저장했어요 / 앱을 열면 정보를 가져와요"), 파일에도 남기지 못한 STORE_FAILED. 제목·보조 줄 간격은 보드와 iOS처럼 6이다(`de01ded`).
- **에뮬레이터 확인(2026-10-07, API 36):** 첫 실행 안내 → 나중에 하기 → 로그인 전 홈, 공유 → LOCAL 카드, `am force-stop` 뒤 대기 줄 유지(실제 Android SQLite `wishlist.db`), 링크 없는 글 → 실패 카드, Google 로그인 → 분류 중 → 5초 뒤 당겨서 새로고침으로 완료, 오프라인 공유 → OFFLINE 카드·"연결되면 보내요" → 네트워크 복구 때 자동 전송, 로그아웃 → Apple 로그인 뒤 Google의 미전송 줄 안 보임(DB에는 Google binding `PENDING`으로 남음), 웹뷰 데이터 삭제 → "방금 삭제했어요".
- **시연 hook 확인(C3 Task 7):** 위 debug extra로 전송 중 계정 전환(binding 유지, 다른 계정에 안 보임, 원래 계정으로 돌아오면 같은 key 전송)과 전송 중 `am force-stop` 뒤 재실행 시 같은 key 재전송을 확인했다. 기록은 [C3 검증 기록](../../history/architecture/client/c3-verification-2026-10-07.md).

## C3 남은 점

- 한글 줄바꿈: 보드는 `word-break: keep-all`인데 Compose는 글자 단위로 끊는다(설정 "다른 기기에/서도"). `WLText` 전체 정책으로 정한다(`LineBreak.WordBreak.Phrase`는 API 33+). [디자인 시스템 알려진 한계](design-system.md#알려진-한계).
- 공유 Activity 창은 전체 화면 투명이라 카드가 보이는 약 2.1초 동안 아래 앱의 터치를 받는다(brief가 정한 테마, 카드 크기 창으로 줄이면 해결).
- `ShareLaunch` 복원 판단은 `lastNonConfigurationInstance`에 기대며 Activity 수준 자동 테스트(Robolectric·instrumentation)가 없다. `NetworkSignals`의 전이 판단도 JVM 테스트가 없다(`ForegroundSignals`의 판단은 `ForegroundTransitionsTest`로 검증).
- `AccountPresenterOwnerTest`는 internal 생성자 때문에 reflection으로 Presenter를 만든다(생성자 시그니처가 바뀌면 runtime에 실패).
- 웹뷰 "방금 삭제했어요"는 `rememberSaveable`이라 프로세스 종료 복원 뒤에도 남을 수 있고, 일부만 지워진 경우에도 성공으로 보일 수 있다.
- 홈 목록은 lazy가 아니다(`Column` + `verticalScroll`). 대기 300개에서 jank 5.6%·PSS 122MB(에뮬레이터). 실기기 profiler 뒤 정한다([C3 성능 확인](c3-performance-checks.md#c3-측정-결과-2026-10-07)).
- 이번 에뮬레이터 DNS 문제로 온라인 SAVED 카드 화면과 네트워크 복구 자동 전송을 Task 7에서 다시 찍지 못했다(Task 5에서는 확인).

## 상품 상세 내비게이션 기반 (C4)

- **계정 범위 route:** `WLRoute.accountScoped`(기본 false). `ItemDetailRoute(itemId)`·`LocalSubmissionRoute(submissionId)`가 true이고 탭 바 없는 가로 밀기다(codec `["item", id]`·`["local", id]`). `WishlistApp`이 `account.state`의 `accountId`를 관찰해 `shouldDropAccountScoped(previous, next)`(이전 값이 non-null이고 다르면)일 때 `navigator.dropAccountScoped()`를 부른다. 모든 탭에서 첫 계정 범위 칸과 그 위를 전환 없이 빼고(아래의 설정 같은 칸은 남는다), 돌려받은 id의 ViewModelStore를 바로 지운다. 로그인(null → A)은 떠남이 아니다. 같은 계정 재로그인은 로그아웃(A → null)을 거쳐 잡힌다. 비교 기준은 composition 동안의 메모리 값이라 프로세스 복원 직후 첫 값은 기준값일 뿐이다(세대만 바뀌는 경우는 상세 화면의 `Initial` → pop 안전장치, Task 10·11).
- **`replaceTop(route)`:** 현재 탭 맨 위 칸을 새 id의 칸으로 바꾸고(`sourceKey`는 이어 받음) `WLNavTransition.Replace`로 cross-fade한다(200ms, 디자인 값이 없어 `dialogIn`에 맞춘 구현 기본값). 탭 첫 화면이거나 전환 중이면 false. 로컬 대기 상세가 서버 항목으로 옮겨질 때(`MovedTo`) 쓴다.
- **칸별 ViewModelStore:** `WLNavigator`가 pop·끌어서 뒤로 확정·`replaceTop`·`dropAccountScoped`로 빠진 칸 id를 snapshot 목록에 모으고 `drainRemoved()`로 한 번씩 내보낸다(저장하지 않는다). `WLEntryViewModelStores`(Activity ViewModelStore의 ViewModel, 구성 변경 동안 유지)가 id마다 `ViewModelStore`를 갖고, `WLNavHost`가 칸마다 `LocalWLEntryViewModelStoreOwner`로 제공한다. lifecycle-viewmodel-compose가 의존성에 없어(새 의존성은 Coil 3만) Compose의 `LocalViewModelStoreOwner` 대신 자체 CompositionLocal을 두고, 화면은 `ViewModelProvider(owner, factory)`로 Presenter owner를 만든다. `WLNavHost`는 전환이 없고 빠진 id가 있을 때 `clearRemoved`로 store를 지워 떠나는 모션 동안에는 ViewModel이 살아 있다. Activity가 끝나면 `onCleared`가 남은 store를 모두 지운다.
- **Task 10 화면의 owner 생성:** `val owner = LocalWLEntryViewModelStoreOwner.current; val vm = remember(owner) { ViewModelProvider(owner, factory)[…] }`처럼 한 번만 만든다. 지운 id는 은퇴해 정식 store가 되살아나지 않고, 빠진 칸이 떠나는 모션 동안 다시 요청하면 임시 store를 받아 그 칸이 composition에서 사라질 때(`releaseStray`) 닫힌다. 구성 변경 복원 뒤 `WLNavHost`가 `retainOnly(navigator.allEntryIds())`로 저장되지 않은 대기 중 빠진 id(전환 도중 회전)의 store를 지운다.
- **끌어서 뒤로 도중 계정 떠남:** `dropAccountScoped`가 그 탭의 `BackGesture`를 끝낸다. 제스처 처리기는 시작 때의 전환 객체가 아직 활성인지 확인해, 아니면 더 되감지 않고 commit·되돌림을 건너뛰고 지금 맨 위 칸으로 고정한다(빠진 칸으로 snap해 store를 다시 만들지 않는다).

## 상품 상세·분석 중·로컬 대기 화면 (C4)

> 2026-10-10 C4 Task 10. 화면 규칙은 [C4 설계](../../superpowers/specs/2026-10-09-client-c4-product-detail-design.md#3-화면과-내비게이션) §3, 검증 기록은 [C4 Android 화면 확인](../../history/architecture/client/c4-detail-verification-2026-10-10.md).

- **화면 위치:** `feature/detail/{ItemDetailScreen,LocalSubmissionScreen,DetailScaffold,DetailText,LocalSubmissionPresenterOwner}`. `AppRoute`가 `ItemDetailRoute(itemId)` → `ItemDetailScreen`, `LocalSubmissionRoute(submissionId)` → `LocalSubmissionScreen`을 debug·release 공통으로 그린다.
- **owner 사용:** 두 화면 모두 `remember(LocalWLEntryViewModelStoreOwner.current) { ViewModelProvider(owner, XOwner.factory(runtime))[…] }`로 칸의 ViewModelStore에 owner를 만든다(`viewModel()` 아님). runtime은 `WishlistApplication.runtime`. 처음 한 번만 `loadOnce(id)`(owner 필드라 구성 변경 뒤 다시 부르지 않고, 프로세스 복원 뒤 새 owner에서는 다시 부른다). pop·`replaceTop`·계정 떠남이 store를 지우면 `onCleared`에서 Presenter를 닫는다.
- **공통 틀(`DetailScaffold`):** 스크롤 본문 위에 뒤로(`detail_back`)·선택 ⋯(`detail_more`)가 떠 있는 `WLTopBar`(안전 영역 + 6, 56, 좌우 20), 첫 내용은 안전 영역 + 68. 하단 고정 "원본 보기"(위 12·좌우 20·높이 56 반전색 pill, 아래 36 또는 내비게이션 막대 + 12)는 PR A에서 `Intent.ACTION_VIEW`다. 탭 바는 route가 숨긴다. 짧은 안내는 C1에 토스트가 없어 위쪽 바 아래 카드색 pill로 3초 보인다(`rememberBriefNotice`).
- **`ItemDetailScreen`:** `DetailKinds.of(item)`로 PROCESSING(222 카드 + 분석 중 타일 + `row_processing`, host 제목, `detail_processing_note`, 저장 시점)·READY/INCOMPLETE(1:1 사진 칸의 `ProductPhoto`, 브랜드·이름·가격 — 없으면 줄을 숨기고 이름은 host + `detail_name_empty`, `metadataCheckedAt`이 있으면 `detail_price_checked`, 정보 카드, INCOMPLETE 안내 카드 한 줄, 저장 시점)·GONE(`detail_not_found` + 닫기)을 고른다. ⋯는 없다(D2). `PullToRefreshBox`와 두 번째 이후 resume(`LifecycleResumeEffect`, lifecycle-runtime-compose 2.9.4는 activity-compose가 가져온다)이 `refresh()`. 항목 없는 로딩은 빈 사진 칸만, 항목 없는 오류는 `errorText` + 다시 시도(NOT_FOUND는 삭제됨 + 닫기), 항목 있는 오류는 항목 유지 + 짧은 안내. 한 번이라도 일을 시작한 뒤의 `Initial`(계정 세대 변경)과 항목 없는 `UNAUTHENTICATED`(로그아웃 상태로 복원된 스택)는 바로 pop한다(`shouldClose`).
- **`LocalSubmissionScreen`:** 같은 222 카드에 대기 타일(대기색, 로그인 전 시계·로그인 뒤 분류 아이콘)과 `DetailText.localTileText`(홈 줄과 같은 `row_*`, 로그인 전은 홈 카드 제목 `home_pending_title`), host 제목, 저장 줄 `home_pending_meta`("N분 전 저장 · 이 기기에만 있어요", 1분마다 `tick`). ⋯ 메뉴에 `local_delete` 하나(보내는 중이면 흐리게·비활성, `WLMenuItem.enabled`). 확인창은 `WLConfirmDialog`에 대상 줄(`WLDialogTarget`: 썸네일 자리 + `local_delete_target`)을 더했다. outcome: `MovedTo` → `replaceTop(ItemDetailRoute)`, `Deleted`·`Gone` → pop, `RemovedOnServer` → `detail_not_found` + 닫기, `deleteFailed` → `local_delete_failed` 안내.
- **전환 중 stack 변경:** `pop`·`replaceTop`은 전환 중 false이므로 화면은 `WLNavigator.whenSettled(route) { … }`로 전환이 끝날 때까지 기다렸다가 다시 시도하고, 그 route가 더 이상 맨 위가 아니면 그만둔다(밀려 들어오는 중에 온 `MovedTo`·`Initial`).
- **표시 함수(`DetailText`, 순수):** `noticeText`·`savedText`(`SavedLabel` → `detail_saved_*`, 여러 인자는 `ResText.args`)·`errorText`(NETWORK·TIMEOUT → 불러오지 못했어요, NOT_FOUND → 삭제됨, 그 밖 → 서버)·`priceCheckedText`(`time_*`를 안에 둔 `ResText`)·`purposeColor(colorKey)`(wire `CORAL`을 소문자로 바꿔 `PurposeKeys.colorKeys`에 있으면 그 토큰, 아니면 null → `textSecondary` 중립 점). 시각은 기기 시간대(`TimeZone.getOffset`)와 1분마다 움직이는 now로 계산한다. JVM 테스트 `DetailTextTest`·`ItemDetailCloseTest`·`LocalSubmissionPresenterOwnerTest`.
- **홈 진입점:** `HomeLinkRow` 전체가 `clickable`(접근성 동작 이름 `home_row_open_detail`)이고 `HomeRow.target`으로 `Item` → `ItemDetailRoute`, `Local` → `LocalSubmissionRoute`를 push한다(로그인 전·후 모두). 로그인 전 줄의 "원본"은 `home_row_open_original` 이름으로 원본 링크 웹뷰를 연다(PR B, 아래 절).
- **DEBUG 분석 진행:** Fake ITEM-03이면 runtime의 상세 GET이 먼저 `DebugAnalysisDriver.advance()`를 부른다(coordinator refresh와 같은 5초 규칙). 상세 진입·당겨서 새로고침만으로 분석 중 → 상세 전환이 보인다(D7). RELEASE·REMOTE는 그대로다([KMP 구조](kmp.md)).
- **사진:** 완료 상세는 1:1 칸(모서리 20) 안 여백 56에 사진을 원래 비율로(`ContentScale.Fit`) 넣고, 로딩·실패·주소 없음은 칸 전체 자리표시다. 다른 호출(기본값)은 Crop.
- **짧은 안내 재표시 방지:** "이미 알린 오류"(상세: 오류 인스턴스, 로컬: 삭제 실패 플래그)를 owner(`takeRefreshNotice`·`takeDeleteFailureNotice`)에 둬 회전 뒤 같은 상태를 다시 읽어도 안내가 다시 뜨지 않는다.

## 원본 링크 웹뷰 (C4 PR B)

> 2026-10-10 C4 Task 13·14·16. 규칙은 [C4 설계](../../superpowers/specs/2026-10-09-client-c4-product-detail-design.md#4-웹뷰) §4와 D6·D13~D16. 화면 확인 사진은 `docs/history/architecture/client/c4-shots/android-web-*.png`.

- **화면 위치:** `feature/web/{WebViewRoute,WebNavigationPolicy,IntentSanitizer,WebExternalApps,WebViewSettings,WebPageState,WebShareSheet,WebViewScreen}`. `AppRoute`가 `WebViewRoute`(http/https + host만, `@ConsistentCopyVisibility`로 `copy()`도 private이라 `of`를 거치지 않는 route가 없다, 계정 범위, 가로 밀기·탭 바 숨김, codec `["web", base64url]`)를 `WebViewScreen`으로 그린다.
- **진입점(Task 16):** 상세·로컬 대기 하단 "원본 보기"(`DetailScaffold`)와 로그인 전 홈 줄 "원본"(`HomeLinkRow`)이 `WebViewRoute.of(url)`을 한 번 만들어(`remember(url)`) 있으면 `navigator.push(route, sourceKey)`("detail/original"·"home/row/<key>/original"), null이면(http/https + host가 아님) 버튼을 0.4 흐림 + `clickable(enabled = false)`로 둔다. 시스템 브라우저(`ACTION_VIEW`)로 여는 `openOriginal`은 지웠다. 웹뷰는 계정 범위라 로그아웃·계정 바뀜에 닫히고(`dropAccountScoped`), 로그인 전 → 로그인(`shouldDropAccountScoped(null, A)` false)에는 남는다.
- **수명:** `WebView`는 칸의 ViewModelStore에 있는 `WebViewHolder`(ViewModel)가 갖는다. 구성 변경·외부 앱 다녀오기 동안 페이지와 기록이 유지되고, pop·계정 떠남으로 store가 지워지면 `onCleared`에서 `stopLoading` → 부모에서 떼기 → `destroy`. 프로세스 종료 뒤에는 새 holder가 route의 원래 URL만 연다(D15). `WebView`는 application context의 `MutableContextWrapper`로 만들고, `AndroidView` factory(`attach`)에서 base를 Activity로, `onRelease`(`detach`)에서 application으로 되돌려 재생성된 Activity를 붙잡지 않는다. `detach`는 view에 부모가 있고 그 부모가 이 AndroidView가 준 부모(`update`에서 기록)가 아닐 때만 건너뛴다(새 AndroidView가 먼저 붙인 경우는 건드리지 않음). 부모가 없는 view도 application context로 되돌려 Activity를 붙잡지 않는다(Task 16에서 고침). 화면 resume/pause에 `WebView.onResume/onPause`. renderer가 죽으면(`onRenderProcessGone`) 그 view를 버리고 실패 덮개를 보이며, `generation`을 올려 새 view를 만든다. 다시 시도·하단 새로고침은 같은 `reload()`이고, 순수 `WebReloadStep`(JVM 테스트)이 view 없음 → 붙을 때 열기, URL 없는 view(크래시 뒤 새 view, URL이 잡히기 전 실패한 첫 로드) → `page.url` 열기, 그 밖 → `WebView.reload()`를 고른다. holder가 `loadUrl`·`reload`를 부르는 순간 `WebPageState.requested()`로 로딩을 표시한다. WebView는 응답 헤더가 와야 `onPageStarted`를 부르므로, 그 전에도 진행 선과 중지가 보이고 다시 시도는 꺼진다(`canRetry`). 그래서 로드 중에는 새로고침·다시 시도를 부를 수 없어 같은 요청이 두 번 가지 않는다(중지가 로딩 표시를 내려 다시 켠다). 실패 덮개는 미리 지우지 않고 `onPageStarted`가 지운다(미리 지우면 빈 화면이 잠깐 보인다).
- **저장소:** 기본 WebView 프로필(data directory suffix 없음), `CookieManager.getInstance()`. 설정 "웹뷰 데이터 삭제"(`WebViewDataCleaner`)가 지우는 저장소와 같다. 쿠키는 계정과 무관한 기기 저장소다.
- **보안 설정(`WishlistWebDefaults`, JVM 테스트로 고정):** JavaScript·DOM storage 켬, `allowFileAccess`·`allowContentAccess` false, `setSupportMultipleWindows(false)`(`target=_blank`·`window.open`은 같은 웹뷰, `window.opener` 손실은 실기기 확인 항목), mixed content `NEVER_ALLOW`, third-party 쿠키 허용, Safe Browsing 기본값. `addJavascriptInterface`는 어디에서도 부르지 않는다(PR 체크리스트에서 코드 검색). `INTERNET` 권한은 라이브러리 manifest에 기대지 않고 앱 manifest에 적었다.
- **탐색 판정:** `shouldOverrideUrlLoading` → `WebNavigationPolicy.decide(schemeOf(url), isForMainFrame, hasGesture(), isAboutBlank(url))`. 안에서 열기는 false, 막기는 true. 외부(바로·확인 후)는 `WebExternalApps.targetOf(url)`로 먼저 대상을 정한다. `intent:`만 `IntentSanitizer`(component·selector 제거, launch flag 전부 제거(`FLAG_GRANT_*` 포함), BROWSABLE)를 거치고(`parseUri`의 `URISyntaxException`과 모든 `RuntimeException`은 fallback 또는 버림), web data·잘못된 intent의 web `browser_fallback_url`은 웹뷰 안(= main frame)에서 연다. iframe에서 온 `intent:`는 사용자 탭이 있을 때만 fallback을 main frame에 연다(`fallbackAllowed`, 광고 iframe의 페이지 바꿔치기 방지). 그 밖의 scheme(`tel:`·`mailto:`·`market:`·`android-app:`·결제 앱)은 `parseUri` 없이 `ACTION_VIEW` + `CATEGORY_BROWSABLE`이다. 사용자 탭 없는 외부 이동은 `WLConfirmDialog` FWebViewExternal(48 바깥 앱 상태색 타일 + phone, `webview_external_*`, 열기 먹색). `WLDialogSpec.icon`(제목 위 머리 타일)과 `onDismissed`(취소·확인·뒤로 모두 닫힌 뒤 한 번)를 이때 더했다. 앞 overlay가 닫히길 기다리던 확인창이 열리지 못하고 버려지면(뒤 `show*`, `dismissAll`, `dismissDialog`) `onDismissed` 대신 `onDropped`가 불린다. 웹뷰는 이때 `onPromptNotShown`으로 막힘 없이 되돌린다.
- **확인창 반복 차단(`ExternalPromptGate`, holder에 둠):** 확인창이 떠 있는 동안 새 확인 요청은 버린다. 사용자가 취소하면 main frame이 **다른 host**(소문자·`www.` 뺀 `DisplayFormat.host`, 위쪽 바와 같은 값)로 `onPageStarted`할 때까지 탭 없는 외부 요청을 버린다(Ruling 13: 같은 host의 재로드·`?n=2` 같은 다른 페이지도 풀지 않는다). 사용자 탭은 항상 바로 연다. Activity 재생성으로 확인창이 사라지면 답하지 않은 것으로 보고(침묵하지 않아 결제 페이지의 재시도는 다시 묻는다), `about:blank` 같은 웹이 아닌 페이지로의 이동은 침묵을 풀지 않는다. 화면이 없을 때 쌓인 요청은 재생하지 않고 버린다. 확인창은 앱 전체 overlay라 웹뷰보다 오래 남을 수 있어, holder `onCleared`에서 `promptGate.close()`를 부르고 열기는 `isClosed`가 아닐 때만 실행한다. 화면이 사라질 때(`DisposableEffect`) 자기 확인창이 맨 위에 열려 있으면 `OverlayHostState.dismissDialog(spec)`(같은 spec 인스턴스일 때만)로 닫는다. 아직 대기 중이면 버린다. 열리는 중이면 다 열리자마자 닫는다(`closeWhenOpened`). 다른 overlay가 위에 있으면 닫지 못하지만, 열기는 막혀 아무 일도 없다.
- **gesture 범위(D16 유지):** `hasGesture()`는 탭 직후의 JS 이동(`setTimeout` 등)과 탭 뒤의 서버 redirect도 탭으로 인정한다. 에뮬레이터에서 탭 → 50ms 뒤 `market:`이 확인창 없이 Play 스토어를 열었다.
- **탭 한 번 = 판정 한 번(iOS와 같다):** Chromium의 `hasGesture()`는 탭의 user activation 동안 모든 이동에 true라, 그대로 두면 탭 한 번 뒤 스크립트가 누른 `tel:`·`kakaotalk://`·`market://`이 모두 확인 없이 열린다. `WebTapBudget`(holder에 둠, JVM 테스트)이 탭을 한 번만 쓰게 한다. gesture로 판정된 첫 frame 이동이 종류와 상관없이(페이지 링크·외부 앱·막힌 URL) 탭을 쓴다. 새 탭은 웹뷰의 `OnTouchListener`가 손가락 하나를 `scaledTouchSlop` 안에서 뗀 탭(스크롤은 아니다), `OnKeyListener`의 key down(뒤로·Esc 제외, Chromium도 key down에 활성화), TalkBack·스위치 접근의 클릭으로 생긴다. 접근성 클릭은 터치 없이 Chromium에 가므로 `AccessibilityClickWebView`가 Chromium의 `AccessibilityNodeProvider`를 감싸 `ACTION_CLICK`만 알린다. 같은 페이지 `#fragment` 링크는 `shouldOverrideUrlLoading`에 오지 않아 탭을 쓰지 않는다(iOS도 맞춤). 실기기 TalkBack으로는 아직 확인하지 않았다. 탭한 http 링크가 서버 redirect로 외부 앱에 가면 확인창을 거친다(redirect도 새 판정, 2026-10-13 결정: 예외를 두면 상태 추적이 늘고 우회 틈이 생긴다).
- **외부 실행:** 모든 `startActivity`는 `WebExternalApps.startSafely`(ActivityNotFound·Security·FileUriExposed를 잡는다). API 30+ 패키지 가시성 때문에 `resolveActivity`는 scheme마다 `<queries>` 없이는 믿을 수 없어, 해석 가능 여부는 실제 실행 결과로 판단하고 앱이 없으면 `browser_fallback_url`을 연다(없으면 아무 일도 없음, D16). `IntentSanitizer`는 하드닝과 웹 URL fallback 고르기(`External.fallbackUrl`)만 하고, "앱 없음" 처리는 `launch` 한 곳에 있다. 외부 요청은 holder의 `Channel`로 화면에 넘겨 회전 중에도 잃지 않는다.
- **막대:** 위쪽 `WLTopBar`(배경색, 닫기 `webview_close` · 가운데 자물쇠 13(https만) + `DisplayFormat.host` 14/700 · 제목 12/500, 제목이 없거나 URL이거나 실패 덮개 중이면 도메인만) + 2px 진행 선(로딩 중이고 100 미만일 때만). 아래쪽(위 8·좌우 12, 아래 32 또는 내비게이션 막대 + 8): 뒤로(기록 없으면 닫기)·앞으로(기록 없으면 흐림) | 새로고침(로딩 중 중지)·공유. 시스템 뒤로는 `BackHandler(enabled = canGoBack && overlay 없음)` → `goBack`, 기록이 없으면 `WLNavHost`의 끌어서 뒤로가 pop한다. 표시 규칙은 순수 `WebPageState`(JVM 테스트). `onPageStarted`는 `WebPageState.started(url)`로 웹 URL일 때만 `url`을 바꾼다(iOS `adopt(currentURL:)`와 같음, `about:blank`에서도 마지막 웹 페이지의 도메인·자물쇠·공유 URL 유지).
- **그리기 영역:** 웹뷰 칸(`Box(weight(1f))`)에 `clipToBounds()`. 그린 내용이 없는 WebView(로딩 중·Chromium 오류 페이지)가 창 전체에 배경을 칠해 위쪽 바(닫기·도메인)를 덮었다(Task 16 에뮬레이터 확인 중 발견·수정).
- **오류:** main frame `onReceivedError`만 `webview_load_failed` + `detail_retry` 덮개(`DetailStatusBlock`). 중지나 다른 이동으로 끊긴 로드(`ERR_ABORTED`)는 WebView가 이 콜백에 넘기지 않아 덮개가 뜨지 않는다(2026-10-13 실기기 확인). 그래서 iOS처럼 오류 코드로 거르지 않는다. `request.url`을 지금 로드 중인 URL과 비교하는 것도 하지 않는다. `onPageStarted`는 redirect 전 주소를, `onReceivedError`는 redirect 뒤 주소를 주어 redirect 뒤의 실제 실패를 숨기기 때문이다. 새 이동에 밀려난 요청은 `ERR_ABORTED`로 끝나 늦은 오류가 정상 페이지를 덮지 않는다. 하위 리소스 오류·HTTP 오류는 무시한다. SSL 오류는 WebView 기본값(취소)이라 안내 없이 빈 페이지가 보인다.
- **공유 시트(FWebViewShare):** `OverlayHost.showSheet`(블러 배경, 웹뷰에도 적용됨을 에뮬레이터에서 확인). 현재 페이지 URL(웹 URL이 아니면 route URL)로 외부 브라우저(`ACTION_VIEW` + BROWSABLE)·링크 복사(`ClipboardManager`, API 33 미만에서만 "링크를 복사했어요" 짧은 안내 — `DetailNoticeLine` 재사용)·다른 앱(`ACTION_SEND` chooser). 줄을 누르면 시트를 닫고 실행한다.

## 카테고리 탭 (C5)

> 2026-10-15 C5 Task 10~14. 규칙은 [C5 설계](../../superpowers/specs/2026-10-14-client-c5-category-design.md), iOS 쪽은 [ios.md](ios.md#카테고리-탭-c5). 화면 확인 사진은 `docs/history/architecture/client/c5-shots/android/`(emulator Pixel_5 API 30, ko-KR — 사용자 지시로 실기기 대신 에뮬레이터).

- **화면 위치:** `feature/category/{CategoryHomeScreen,CategoryListScreen,CategoryCard,CategoryFormSheet,CategoryPickerSheet,CategoryLayout,CategoryRoutes,CategoryText,PhotoPagePlanner}`. route `CategoryListRoute(hint)`는 탭 바를 보이는 slide·계정 범위이고, codec token은 필드별 base64url `category/<id>/<b64 이름>/<parentId>/<b64 상위>/<kind>`. 모듈은 나누지 않았다(C3-D10 유지: feature 폴더 경계로 충분하고 빌드 시간 문제가 없다).
- **owner:** 공용 `CategoryPresenterOwner<P : Presenter>` 하나를 칸별 `ViewModelStore`(C4)로 둔다. shared Presenter 생성자가 internal이라 owner 수명은 가짜 Presenter로 테스트한다.
- **첫 화면:** 레일 124dp + `VerticalPager`(300ms `emphasized` 스냅). 넘치는 페이지는 안쪽 스크롤이 끝난 뒤 남은 끌기를 페이저로 넘긴다(`OverflowToPager`). 갱신 결과가 넘김 직후 오면 페이저는 마지막으로 멈춘 상위에 맞춘다. 목록에서 편집이 저장되면 앱 전역 `CategoryChanges` 카운터가 올라 첫 화면이 돌아올 때 `refresh()`한다(목록이 덮는 동안 첫 화면 composition이 없기 때문).
- **목록:** `Masonry2Col` + `PhotoPagePlanner`(페이지 단위 skeleton, 3초, 디코드 상자 열 폭 × 열 폭×3 FIT, 동시 6개 semaphore). 비율은 Coil이 그 상자로 디코드한 결과 크기에서 얻는다(비율 오차 1px 이내). 화면 밖 카드의 개별 취소는 없고 화면을 떠나면 함께 취소된다. 목록이 다시 시작되거나(앞부분 id가 다름) 배치한 카드의 사진 URL이 바뀌면(`restartsLayout`) 배치 상태 묶음 `PhotoGridLayout`(페이지·planner·비율)을 새로 만들어 처음부터 다시 배치한다. 이전 묶음의 페이지 작업이 아직 돌아도 그 묶음에만 쓰고 화면의 묶음은 건드리지 못한다. `CategoryPhotoBook`은 사진 크기를 URL별로 다시 잰다. 측정 결과는 그 카드의 마지막 측정 요청일 때만 남고(`PhotoMeasurements`), 배치는 카드의 현재 사진 URL에서 잰 크기만 쓴다. 바뀌기 전 사진의 늦은 응답은 버린다.
- **입력:** `WLInput(limitUnit = InputLimitUnit.CodePoint)`. IME 조합 중에는 자르지 않는 기존 경로를 그대로 쓴다([QA-CLI-017](../../learning/client/q-and-a/QA-CLI-017-code-point-input-limit.md)).
- **시트:** `OverlayHost.showSheet(dismissGuard = { SheetDismiss.Allow | Block | Confirm }, onConfirmDismiss, selfLaidOut)`. guard는 막 누르기·끌기·뒤로에 모두 적용된다. 폼은 `selfLaidOut` + `WLSheetBody`로 머리 고정·본문 스크롤·버튼 줄 하단 고정(내비게이션 막대·IME 위). 제출 중 주 버튼은 `WLButton(loading = true)`(20dp 진행 표시, 눌리지 않음, TalkBack은 글자를 읽음).
- **DEBUG:** `DebugSeedImages`(`seed.wishlist.invalid` `/tall/` 1:4, `/slow/` 5초), launch extras `wl.fake.longCategory`(120개), `wl.fake.delayCategoryCreate`(ms), `wl.fake.editCategory`(`<id>|<name>`), 목적 탭 데모 끝의 "카테고리 선택 시트 열기".
- **남은 점:** 실기기(Flip6) 확인은 하지 않았다(에뮬레이터만). 409 재조회 중 진행 표시는 기기에서 따로 찍지 않았다. Compose 제스처·IME 조합은 단위 테스트가 없다(Robolectric 없음).

## 목적 화면 (C6)

실제 목적 탭은 `feature/purpose`에서 KMP Purpose Presenter에 연결한다. -22dp 카드 겹침과 펼친 ID를 유지하며 생성은 custom overlay sheet의 고정 footer·IME code point 입력을 사용한다. 상세는 계정 범위 route이며 기존 `WLHeaderSheet`의 드래그·nested scroll·실측 기본 높이를 사용해 색 면을 고정하고 머리를 연속 변형한다. 폼과 상세 Presenter는 entry ViewModelStore에 묶인다.

후보 목록은 C5 사진 배치·loader를 재사용하며 판매처·마지막 확인 시각을 표시한다. 후보 → 상품 상세는 slide다(C5 PR B 사진 공유 요소 전환은 카테고리 목록만, `CategoryCard.sourceKey` 없음). 사진 배치 상태는 카테고리 목록과 같이 칸 ViewModelStore에 둔다(2026-10-27 develop 통합). 후보 추가·삭제·종료·끝난 비교는 사용자 답변에 따라 비활성 진입점을 유지한다. 후보 0개에는 비교 끝내기를 숨긴다.

[검증·남은 제약](../../history/architecture/client/c6-purpose-implementation-2026-10-24.md).

C6 PR #23 후속에서 목적 편집 취소·버리기는 폼의 `recoveredDetail`이 있으면 상세에 먼저 적용한다. 사용자가 복구 후 다시 수정한 초안은 버리고, 서버에서 읽은 이름·색·version을 유지하여 재편집 시 같은 오래된 version으로 저장하지 않는다.

## 홈·연속 처리·목록 anchor (C7)

- **홈:** `feature/home`의 `HomeLoggedInContent`(분석 대기 카드 → HOME-01 그룹 → 실패 시 재시도 카드), `HomeTodoCard`(접힘 시작, 화살표 200ms 180°, 미리보기 캐러셀 최대 4), `HomePurposeSummary`(비교 중인 목적 3개·목적 전체). `HomeScreen`은 composition 진입마다 `appeared()`, 두 번째 이후 resume에서 `foreground()`를 부른다(C6 재등장 패턴).
- **연속 처리:** `feature/flow`. `HomeFlowRoute`(계정 범위, 탭 막대 없음, 시작 anchor는 base64url 인코딩), entry ViewModel `HomeFlowOwner`, `ReviewFlowScreen`·`ReviewCardStack`(던지기 340 `throw`, 회전 중심 50%/90%, 뒤 카드 2장, `pointerInput`은 고정 Box에 두어 속도를 stack 좌표로 측정), `FillFlowScreen`(내용만 320 `standard` 넘김, 건너뛰기만 동작), `FlowSummary`. 판정 순수 함수는 `CardThrowMath`(iOS와 같은 값·Ruling 6). 문자열은 새 `home_flow_strings.xml`(ko·en)에 두어 #22와 겹치는 `strings.xml`을 건드리지 않는다.
- **목록 anchor:** `feature/category/ListAnchor.kt`가 masonry `Column`의 배치된 카드 위치로 첫 보이는 카드를 정하고 restore token을 한 번 적용한다(같은 카드면 카드 안 offset 유지). 위쪽 끝 `loadNewer`는 끝을 떠났다 돌아올 때만 다시 부른다(Ruling 9). 카테고리 목록과 목적 상세가 공유한다.

[구현·검증](../../history/architecture/client/c7-home-review-flow-implementation-2026-10-24.md).

## 카드 사진 → 상세 사진 전환 (C5 PR B)

> 2026-10-15 C5 Task 20·21. 규칙은 [C5 설계](../../superpowers/specs/2026-10-14-client-c5-category-design.md) §4·D4, 기록은 [PR B 구현 기록](../../history/architecture/client/c5-pr-b-implementation-2026-10-15.md), iOS 쪽은 [ios.md](ios.md#카드-사진--상세-사진-전환-c5-pr-b).

- **진입:** 카테고리 목록 카드만 `ItemDetailRoute(itemId, viaPhoto = true)`(`WLPushStyle.Photo`, codec `["item", id, "photo"]`)로 연다. 홈 줄은 그대로 slide다. 카드 사진 칸과 상세 사진 자리가 `wlSharedPhoto(sourceKey)`로 이어지고 sourceKey는 `category/<categoryId>/<itemId>`(`cardSourceKey`)다. 화면은 이것과 진입 방식 인자 말고 바뀌지 않았다.
- **전환 중 사진 보유(`navigation/PhotoHandoff`):** 셸(`WishlistApp`)이 하나 갖고 `LocalPhotoHandoff`로 준다. 카드는 Coil 성공 결과의 `Image`·`MemoryCache.Key`를 기억해 두었다가 누를 때 push가 성공하면 새 맨 위 칸 id로 `hold`한다. 상세(`DetailSharedPhoto`)는 상세 크기 사진이 그려지기 전(받는 중·실패)에 handoff 카드 사진을 직접 그리고(`detailPhotoUnder`, 없으면 자리표시), 요청에는 카드 key만 `placeholderMemoryCacheKey`로 준다. 요청의 `placeholder`로 넘기면 요청이 카드 bitmap을 상세가 떠 있는 동안 붙잡고, 실패하면 Coil이 아무것도 그리지 않아 칸이 비었다(독립 리뷰). 상세 사진이 그려지고(`detailDrawn`) push 전환이 끝나면(`motionEnded`) 놓는다. 칸이 빠지면 `WLNavHost`(전환 뒤 `clearRemoved`가 돌려준 id)와 계정 떠남(`dropAccountScoped`)이 `drop`한다. 칸 id·탭은 `LocalWLEntry`로 받는다.
- **뒤로(역방향):** Compose 공유 요소는 overlay에 들어오는 쪽(pop이면 카드) 내용을 그린다. 상세는 지금 그리는 이미지를 `showing`으로 알리고(화면이 이미 든 객체라 메모리가 늘지 않는다), 카드 사진 칸은 그 상세가 떠나는 동안(`PhotoHandoff.isLeaving`: 끌기는 스택 맨 위, pop은 스택에서 빠진 칸)만 `reverseFor`로 그 이미지를 그린다. 판정을 같은 composition에서 navigator snapshot으로 읽어 뒤로 첫 프레임부터 상세 사진이다(effect로 넣으면 한 프레임 늦다).
- **상세 사진 자리:** 1:1 칸(카드색, 모서리 20) 안 여백 56에 사진 비율 상자가 공유 요소다. 비율은 handoff 사진 크기 → 그린 상세 사진 크기 순(`detailPhotoRatio`, 날아가는 도중 상세 크기 사진이 와도 목표가 튀지 않게)이고, 둘 다 없으면 칸 전체 자리표시가 같은 모션으로 커진다. 사진 자리는 항목을 받는 첫 프레임부터 상품 표시까지 한 노드다(`keepsSharedPhotoSlot`). 목표 노드가 날아가는 도중 바뀌면 사진이 카드 자리에 머물다 튀었다.
- **모서리:** overlay에는 들어오는 쪽 내용이 그려지므로 들어오는 쪽만 전환을 따라 모서리를 바꾼다(`photoCorner`, overlay clip도 같은 모서리 — 고정 20이면 push 끝에서 0으로 튀었다): push는 상세가 20 → 0(보드 FProductDetail 칸 안 사진은 모서리 없음), pop은 카드가 0 → 20. 떠나는 쪽은 그대로라 모서리가 한 방향으로만 바뀐다. **사용자 확인 대기**(PR B 기록).
- **목록 사진 배치 보존(`CategoryGridState`·`CategoryGridHolder`):** 지금 배치(`PhotoGridLayout`: 페이지·배치 비율)와 사진 크기(`PhotoMeasurements`, 사진 URL별)를 목록 칸의 ViewModelStore에 둔다. 상세가 열린 동안 목록은 composition을 떠나므로 `remember`에 두면 돌아올 때 memory cache가 비어 있으면 skeleton부터 다시 배치해 스크롤 위치(D3·C7 anchor)와 사진이 돌아갈 카드를 잃었다(PR B 기기 확인에서 발견). 다시 시작(새로고침·사진 URL 변경)은 PR A 리뷰 규칙대로 `PhotoGridLayout`을 통째로 바꾸고, 이전 배치의 작업은 새 배치를 건드리지 못한다. 2026-10-27 develop 통합에서 PR B의 자체 배치 클래스를 이 구조로 바꿨다. 목적 상세 후보 목록(C6)도 같은 `CategoryGrid`라 함께 적용된다.
- **DEBUG:** launch extra `--ez wl.debug.clearImageMemory true`는 카드를 누를 때·상세가 뒤로 떠나기 시작할 때 Coil memory cache를 비운다(`PhotoTransitionDebug`). logcat `WishlistImages`가 로더 요청(`start`)과 fetch(`fetch`, cache에 없어 받거나 만듦)를 따로 적는다.
- **남은 점:** 에뮬레이터 API 30에는 predictive back이 없어 끌어서 뒤로·취소는 기기에서 보지 못했다(`PredictiveBackHandler` seek 경로는 slide와 같다). 120개 목록에서 돌아올 때(사진·slide 모두) 목록 재구성으로 에뮬레이터 DEBUG 빌드 프레임이 느리다(PR A부터, 성능 기록).

## 상품 편집·보완·삭제·사진·연속 처리 저장 (C8)

- **상세:** `feature/edit`(`ItemEditHost`·`EditParts`·`EditFields`·`EditDialogs`·`FillContent`·`PurposeSheet`·`PickerSheets`·`EditText`). ⋯ `WLMenu`(분석 중은 삭제만), 그 자리 편집(`WLUnderlineField`, 200 code point 입력 제한), 정보 보완 보기·편집, 변경 버리기 확인, 삭제 확인(`WLDialogSpec`에 `titleAction`·`body`·`confirmState`·`keepOpenOnConfirm`·`dismissBlocked`; 삭제 중에는 뒤로가기·스크림으로 닫히지 않음), 목적 시트(같은 시트에서 C6 만들기 폼). 알림은 기존 짧은 알림 줄이고 `consumeNotice()`로 소비한다.
- **사진:** `PickVisualMedia`(이미지만) → `PhotoEncoder`(백그라운드, EXIF를 픽셀에 반영, 긴 변 ≤ 2048, JPEG 85→60) → `pickPhoto`/`pickFillPhoto`. 순수 계산 `PhotoEncoding`. 기기 미리보기와 업로드·실패 표시는 `EditPhoto`. `PhotoPicks.waiting`이 인코딩부터 draft에 새 token이 보일 때까지 `저장`·`저장하고 다음`·`다시 분석하기`를 잠그고, Presenter가 받지 않은 pick은 대기를 끝내고 "사진을 올리지 못했어요"를 보인다. 디코드 OOM도 "이 사진을 열 수 없어요"다.
- **이미지 key:** Coil은 **`diskCacheKey`만** `product.imageKey`로 둔다. 메모리 key는 URL + 크기 그대로라 C5 카드·상세 전환이 유지된다([QA-CLI-020](../../learning/client/q-and-a/QA-CLI-020-image-memory-key-keeps-size.md)). C5 handoff는 URL에 묶인 그대로다.
- **연속 처리:** 던지기 시작에 `confirm()`/`defer()`(C7 모션·시간 그대로), `변경`은 C5 카테고리 시트·목적 시트(연 카드의 id를 기억해 맨 앞 카드가 바뀌었으면 결과를 버림), 카드는 `draft`를 위에 얹어 그리며 사용자가 바꾼 필드의 AI 안내 줄은 뺀다. 마지막 결정 저장 중·반환 카드·409 안내 문구, 보완 카드 입력·`저장하고 다음`·`다시 분석하기`. 문구는 `edit_strings.xml`·`home_flow_strings.xml`.
- **DEBUG:** `DebugSeedImages.MediaFetcher`가 `media.wishlist.invalid`를 `fakeMediaBytes`로 응답한다(debug source set만). `DebugBroadcasts`(`editItem`·`failItem`·`holdPhoto`·`openItem`·`reanalyzable`·`delayReview`). 에뮬레이터 API 30이라 실제 Photo Picker는 DocumentsUI 대체였다.

[구현·검증](../../history/architecture/client/c8-item-mutations-implementation-2026-10-27.md) · [화면](../../history/architecture/client/c8-shots/INDEX.md).
