# Kotlin Multiplatform 구조

> 상태: **확정** — UI가 아닌 domain/data/sync 계층을 공유한다.

## 공유 대상

- `WishlistItem`, `Product`, `Category`, 처리 상태 같은 domain model
- Repository interface와 구현
- URL normalization 및 입력 검증 규칙
- API client, 인증 헤더 연결 지점
- local database/cache 및 sync 정책
- Create/Fetch/Update category 같은 UseCase

## 플랫폼별 구현이 필요한 대상

- HTTP engine과 secure storage
- local database driver
- 앱 생명주기, push notification, 네트워크 상태 감지
- Share Extension/Receiver 및 UI

## 선택 이유

동일한 동기화·상태 규칙을 두 번 구현하는 비용을 줄이면서도, iOS와 Android의 native UI 품질과 플랫폼 관례를 유지한다.

## 초기 구현

- 클라이언트는 `client/` 독립 Gradle build이며 `:android`, `:shared`, `:localdb` 모듈이다(`:localdb`는 C2 Task 7에서 추가, 아래 "모듈 구성").
- shared target은 Android, `iosArm64`, `iosSimulatorArm64`다. Android는 공식 KMP library plugin, iOS는 static `Shared.framework` direct integration을 사용한다.
- 지원 하한은 Android 8(API 26), iOS 17이다.
- 현재 공통 코드는 두 앱 연결을 확인하는 `AppInfo`와 아래 공통 결과·인증 세션 계약을 포함한다. 상품 모델·상태 정책, Create/Get 저장소 인터페이스와 보드 시드, Fake·Remote(ITEM-01·03)·로컬 캐시와 이를 조립하는 `SharedRuntime`, C4가 확장할 상품 상세 Presenter 기반을 포함한다. C3에서 fake 인증 facade(`AuthFacade`), 공유 수신·전송 조정기(`SubmissionCoordinator`), 로컬 schema v2, 로그인·홈 Presenter를 더했다(아래 C3 절). 나머지 화면 비즈니스 기능은 단계별 후속 구현 대상이다.

## 구현 구조

> 2026-10-05 결정 — [ADR-027](../../history/architecture/client/ADR-027-client-implementation-strategy.md), [구현 로드맵 설계](../../superpowers/specs/2026-10-05-client-implementation-roadmap-design.md)

| 영역 | 선택 |
| --- | --- |
| HTTP·JSON | Ktor client(OkHttp / Darwin), kotlinx.serialization |
| local DB | SQLDelight |
| DI | Koin(`:shared` 안 internal 조립, runtime별 격리 `koinApplication`. 앱은 `SharedRuntimeFactory`만 호출) |
| Swift 연결 | SKIE(Flow·suspend → AsyncSequence·async). 미지원 시 KMP-NativeCoroutines |
| 인증 | 플랫폼별 Firebase 공식 SDK가 공개 콜백 `PlatformTokenSource`를 구현해 `RemoteConfig`로 전달(KMP 내부 `AuthTokenProvider`는 `internal`) |
| 설정 저장 | SQLDelight `app_state` 표(C3-D7: fake 계정·첫 실행 안내, C5: 계정별 마지막 카테고리 상위 `category.lastGroup.<accountId>`). multiplatform-settings는 도입하지 않았다(C5, 새 의존성 없이 같은 표로 충분) |
| 테스트 | kotlin.test, Turbine, Ktor MockEngine |

공유 코드는 `:shared`의 패키지로 경계를 나눈다. SQLDelight plugin·schema·생성 코드만 내부 모듈 `:localdb`에 둔다.

```text
core/  model/  data/remote/  data/local/  data/fake/  repository/  domain/  presentation/
```

- 의존 방향은 `presentation → domain → repository(interface) ← data(remote | fake | local)`이다.
- `presentation`의 Presenter(`StateFlow<State>` + intent)가 화면 데이터, 로딩·오류, 편집 초안과 dirty 여부, 연속 처리 진행, 409 복구 상태를 소유한다.
- `repository`는 서버 API ID 단위 인터페이스다. Fake·Remote·UNAVAILABLE을 API ID마다 명시한 `RepositoryBindings`로 고르고(build mode에서 추론하지 않는다), 서버 묶음이 끝나면 API ID 단위로 Remote로 바꾼다. 같은 계약 테스트를 양쪽에 실행한다.
- 서버가 아직 고정하지 않은 필드·오류 코드는 `CONTRACT-PENDING(<API-ID>)`로 표시하고 DTO·매퍼 안에만 둔다.

**모듈 구성(계획과 다른 점):** C2 계획의 Architecture는 `:shared` 한 모듈이었다. SQLDelight 생성 클래스는 `public`만 가능해서 `:shared`에 두면 `Shared.h`(ObjC header)에 노출되므로 internal 모듈 `:localdb`로 분리했다. `:shared`는 `implementation`으로만 의존하고 export하지 않으며, iOS 앱 target은 `-lsqlite3`를 직접 링크한다. 결정 기록은 [C2 `:localdb` 모듈 분리](../../history/architecture/client/c2-localdb-module-split-2026-10-07.md).

빌드 명령과 검증 제한은 [client 실행 가이드](../../../client/README.md), 상세 근거와 핸드오프 검토는 [초기 셋업](initial-setup.md)에 정리한다.

## 공통 결과·인증 세션 경계

> 2026-10-07 Task 2a 구현 — 이 절은 결과·세션 gate의 확정 계약이다. token adapter·transport·repository·Presenter 연동은 후속 task에서 검증한다.

- `ClientResult<T>`는 `Success(value)` 또는 `Failure(ClientError)` 한 겹이다. 공통 오류 종류는 `UNAUTHENTICATED`, `SESSION_CHANGED`, `NOT_FOUND`, `CONFLICT`, `VALIDATION`, `RATE_LIMITED`, `NETWORK`, `TIMEOUT`, `SERVER`, `INVALID_RESPONSE`, `UNAVAILABLE`이다. `ClientError`의 `code`, `requestId`, `currentVersion`, `retryAfterSeconds`는 nullable이며 기본값은 null이다.
- `AuthSession.state`는 읽기 전용 `StateFlow<SessionSnapshot>`다. 초기값은 `(accountId=null, generation=0)`이며 account ID는 플랫폼 인증 SDK의 안정 ID다. 서버 owner UUID와 구별한다. 한 runtime의 모든 소비자에는 같은 `AuthSession`을 주입한다.
- `MutableAuthSession.changeAccount` 호출마다 generation을 증가시킨다. 로그인·로그아웃·같은 계정 재로그인·이미 로그아웃한 상태의 세션 변경도 새 세대다. token refresh는 이 메서드를 호출하지 않으므로 세션을 유지한다.
- `withCurrent(snapshot)`는 단일 Mutex 안에서 현재 account ID와 generation을 모두 비교한다. 다르면 operation을 실행하지 않고 `SESSION_CHANGED`를 반환한다. 같으면 operation의 성공·실패 결과를 그대로 반환하며 `CancellationException`을 전파한다. gate를 기다리는 동안 계정이 변경되면 잠금을 획득한 뒤 최신 snapshot으로 다시 비교한다.
- 계정 변경과 짧은 commit은 같은 gate로 직렬화한다. 잠금 순서는 **session gate → FakeStore/DB**다. token callback, network, 지연은 gate 밖에서 수행하고 store/DB commit만 안에서 수행한다. gate 내부에서 `changeAccount`나 `withCurrent`를 다시 호출하지 않는다. store를 잠근 채 session gate를 기다리는 역순도 금지한다.
- 이 계약은 Android 모듈과 후속 Kotlin 조립 코드가 사용할 수 있도록 Kotlin `public`이다. generic suspend `withCurrent`만 `@HiddenFromObjC`로 숨긴다. Swift UI는 후속 구체 model/state와 non-suspend runtime facade를 사용하며 `AuthSession`을 구현하거나 generic 결과를 UI 계약으로 사용하지 않는다. `ClientError`는 후속 구체 state의 오류 필드에도 사용할 수 있다.
- 실행 의존성 계약은 `Clock.now(): kotlin.time.Instant`, `IdGenerator.newId(): String`, `RuntimeDispatchers(default, io)`다. 실제 플랫폼 Clock·UUID·dispatcher 조립은 후속 단계에서 주입한다.

공통 테스트는 초기 상태·계정/세대 변경·읽기 전용 상태 발행·결과 단일 래핑·stale operation 미실행·취소 전파/대기 취소·commit과 계정 변경 순서를 Android host와 iOS simulator에서 같은 suite로 검증한다. 동시성 테스트는 coroutine barrier를 사용하고 실제 시간 대기를 하지 않는다.


## 상품 모델·상태 정책 경계

> 2026-10-07 Task 2b 구현 — 서버 기준은 Task 1에서 병합한 B2 `1c6d949081d47ddb28e60c00eda44b4aa0d91fb0`의 `WishlistItemDtos.kt`·`WishlistItemPolicy.kt`·정책 테스트다. 이 절은 공통 snapshot과 Fake 정책 계약이며 HTTP DTO·저장소·formatter 구현을 포함하지 않는다.

- `WishlistItem`은 raw string ID·`clientSubmissionId`·양수 `version`·`sourceUrl`과 `ProductSnapshot`, `ItemCategory`, `ItemPurpose`, `ItemAnalysis`, review/lifecycle, 서버 `requiredAction`·`allowedActions`, 생성·갱신·수동 완료·기기 공유 시각을 보관한다. 상태 축과 수동 완료는 독립적이다. 모델은 서버 행동을 재계산하지 않으며 UI는 `WishlistItem.allowedActions`를 직접 읽는다.
- `ProductSnapshot`은 nullable 이름·이미지 URL·정밀 가격·통화·브랜드·판매처·metadata 확인 시각·이름/이미지 출처를 보존한다. `ItemCategory`는 nullable ID·source·missingReason·name·parentId·raw kind를 보존한다. category ID가 있으면 missingReason은 null이어야 한다. `ItemPurpose(id, source)`는 사용자가 목적을 해제한 `(null, USER)`도 허용한다. 분석의 공개 `failureCode`는 nullable raw string이다.
- `Category(id, name, parentId, kind, version)` 한 목록으로 B2 상위 그룹(`G001`~`G011`, parent/kind/version null), 공용 leaf(`C001`~`C087`, G-ID parent, PUBLIC, version null), custom leaf(UUID, G-ID parent, CUSTOM, 양수 version)를 표현한다. kind는 nullable raw string이므로 새 kind를 보존한다. ID는 UUID 타입으로 제한하지 않으며 UUID 검사는 생성·요청 경계의 책임이다. C1 보드의 사용자 분류 이름은 후속 시드에서 custom UUID leaf로 매핑한다.
- `Purpose`는 raw ID·name·nullable description·raw colorKey/iconKey·version·createdAt/updatedAt의 최소 snapshot이다. 알려진 키는 `PurposeKeys`에 제공하되 새 키도 모델에 그대로 보관한다. `Archive`는 ID·title·originalPurposeId·목적 표시 snapshot·createdAt만 둔다. 이는 과거 표시용 모델이며 아직 구현되지 않은 archive wire·후보 페이지·복원/삭제 명령 계약을 확정하지 않는다.
- `LocalSubmission`은 clientSubmissionId/sourceUrl/sharedAt/accountBinding/submissionStatus/lastSubmissionError/retryAfter를 보관한다(C3 Task 1에서 createdAt→sharedAt, serverItemId 제거, retryAfter 추가). 상태는 PENDING/SUBMITTING/FAILED이며(ACCEPTED 제거: accept는 같은 transaction에서 행을 지운다) 마지막 오류는 nullable `ClientError`다. 기본은 미귀속 PENDING이다. Swift는 `sharedAtIso`를 쓴다.
- Kotlin 모델 시각은 `kotlin.time.Instant`다. framework의 Instant 타입은 `KotlinInstant`로 노출되므로 Swift는 공개 `createdAtIso`, `updatedAtIso`, `manualCompletionAtIso`, `clientCreatedAtIso`, `metadataCheckedAtIso` 문자열 getter를 사용한다(각 모델이 가진 시각만 제공). nullable 시각은 nullable 문자열이다. Kotlin의 `Purpose.description`과 `ArchivePurposeSnapshot.description`은 property-target `@ObjCName`으로 Swift의 `purposeDescription`에 노출해 `NSObject.description()` 충돌을 피한다. 모든 snapshot은 Android/Swift 구체 state가 사용할 수 있도록 public이다.
- Fake만 `evaluateItem`을 호출해 저장할 행동을 채운다. 순서는 비ACTIVE → PROCESSING → 이름 누락 → EXTRACTION_UNRESOLVED → AI_ABSTAINED/AI_RESPONSE_UNUSABLE → CUSTOM_CATEGORY_DELETED → 이유 없는 category 누락 → PENDING 검토다. 수동 완료 후에는 원래 analysis를 보존하고 MANUAL_COMPLETE/REANALYZE/REVIEW를 더 허용하지 않는다. READY의 삭제된 category는 EDIT로 재지정한다. DEFERRED는 검토를 다시 요구하지 않는다. `evaluateItem`은 상태 축만 읽고 이미 저장된 `requiredAction`/`allowedActions`를 입력으로 쓰지 않는다. analysis UNKNOWN이면 서버가 준 행동 목록이 없으므로 `(UNKNOWN, 행동 없음)`이다.
- `sanitizeAllowedActions(analysisStatus, requiredAction, actions)`는 후속 Remote mapper의 매핑 경계에서만 사용한다. analysis 또는 requiredAction이 UNKNOWN이면 제공된 행동 중 DELETE만 남기며 서버가 허용하지 않은 DELETE를 만들지 않는다. 알려진 상태는 입력 행동을 유지한다. review/source/missingReason의 설명용 UNKNOWN은 서버 행동을 변경하지 않는다. unknown wire action 제거와 unknown lifecycle의 INVALID_RESPONSE 처리는 후속 HTTP mapper에서 담당한다.
- `homeActionGroup(requiredAction)`은 서버 requiredAction을 홈 그룹에 투영하는 별도 함수다. INFORMATION_COMPLETION/CATEGORY_ASSIGNMENT/CATEGORY_REASSIGNMENT는 같은 정보 보완 그룹이며 NONE/UNKNOWN은 그룹이 없다. `isListEligible`은 ACTIVE·이름/category 존재를 요구하고 analysis/requiredAction UNKNOWN을 제외한다. PARTIAL도 최소 정보가 있으면 목록에 포함하며 설명용 UNKNOWN으로 제외하지 않는다.
- `DecimalAmount.parseOrNull`은 `[+-]?[0-9]+(\.[0-9]+)?` 형태의 plain decimal만 받아 canonical 문자열을 만든다. 양수 부호·정수 선행 0·소수 끝 0을 제거하고 음수 0을 `0`으로 정규화한다. 일반 음수·큰 정밀 값은 유지하며 Double 변환·지수 확장·자리 수 상한·metadata precision 가정을 넣지 않는다. malformed/nonfinite는 null이다. `ApiId`는 ITEM 8/HOME 2/DUP 2/CAT 6/PUR 8/ARC 9/MEDIA 2의 37개와 각 wire ID를 제공한다.

독립 기대값 표와 별도 홈 투영 표로 Fake 정책을 검증하며, 서버 행동 보존과 UNKNOWN 정제·B2 category snapshot·모델 불변식·decimal 안전 파싱·API ID 누락/중복을 두 공통 테스트 runtime에서 실행한다. simulator framework 링크와 작은 Swift typecheck는 ISO 문자열 getter·목적 설명 이름·non-throwing decimal 파싱 노출을 확인한다. 실제 화면·HTTP·저장소 동작은 이 검증 범위가 아니다.


## 저장소 인터페이스·보드 시드 경계

> 2026-10-07 Task 4 구현 — Create/Get 인터페이스·결정적 시드와 abstract 공통 계약 harness를 준비했다. Fake backend·Remote wire 실행 검증은 Task 5·6b에서 수행한다.

- `CreateItemRepository`는 ITEM-01의 `CreateItemCommand(submissionId, sourceUrl, clientCreatedAt)`를 받아 snapshot을 반환한다. 같은 로컬 공유는 같은 UUID key를 재사용하며, 같은 URL을 다시 공유할 때는 새 key다. `sourceUrl`은 원문 그대로 보관한다. 이 경계에서 trim/정규화 또는 네트워크 URL 검증 정책을 추가하지 않는다. `GetItemRepository`는 owner 범위의 ITEM-03 조회다. 계정 gate와 backend 조립은 후속 task 책임이다.
- `CatalogRepository`는 category/purpose/item 시드 조회 경계이며 nullable categoryId/purposeId로 실제 membership을 제한한다. 목록 paging·count·SELECT/BROWSE·facets 같은 서버 wire 계약을 지정하지 않는다. 시드 조회가 CAT-01/PUR-01/ITEM-02의 Remote 구현 완료를 뜻하지 않는다.
- `BoardSeeds.create(clock, ids)`는 같은 clock 값·같은 UUID 공급 순서로 같은 `BoardSeedData`를 만든다. B2 공용 taxonomy와 registry의 G/C-ID를 그대로 사용한다. 보드 상위는 G001~G007과 G011의 8개이며 전체 SELECT taxonomy의 11개와 구별한다. flat category 목록은 8개 상위와 30개 보드 leaf다. 공용 taxonomy에 없는 오디오 케이블·DAC/백패킹 소품/레고는 각각 G003/G006/G007 아래의 owner custom UUID leaf(version 1)다.
- 시드는 보드 목적 7개와 중복을 합친 헤드폰 8개만 포함한다. 여행 캐리어 목적은 비어 있다. 긴 이름·homeProducts 넘침 예시는 별도 UI fixture여서 여기에 목적/상품을 추가하지 않는다. 목적·상품·clientSubmissionId·custom category ID는 주입한 생성기로 공급한다. 가격은 원래 decimal 문자열을 `DecimalAmount`로 읽고 Float/Double로 변환하지 않는다.
- `WishlistItem`은 category-list snapshot을 기준으로 한다. Marshall MAJOR V는 purpose null·PENDING이며 출퇴근 목적의 실제 membership은 4개다. `BoardDisplayMetadata`에는 보드 category chip 숫자(합계 69), 목적 candidate 숫자(출퇴근 5), l/c 카드별 사진 색·비율·caption을 보관한다. c5 Marshall과 AirPods의 다른 사진은 같은 item ID의 표시 fixture로 남기며 domain 상품을 복제하지 않는다. metadata는 repository query/filter/count에 전달하거나 읽지 않는다.
- test-only `RepositoryContractFixture`는 같은 store의 owner context를 바꾸고 분석 완료·삭제를 제어한다. abstract `RepositoryContractTest`는 생성/replay의 같은 ID·최초 공유 시각·최신 상태, 새 key의 새 상품, 원문 URL 충돌, owner 격리, 없는 항목/삭제 GET 404와 replay tombstone 시나리오를 제공한다. 신규 201/replay 200은 도메인 결과에 넣지 않고 Task 6b transport 테스트가 검사한다. Task 4에는 concrete factory가 없어 이 contract suite는 실행되지 않았다.

시드 테스트 8개와 기존 공통 테스트를 Android host·iOS simulator에서 각각 실제 실행했다(각 55개, 실패/오류/skip 0). API별 서버 B단계·클라이언트 C단계·Fake/Remote/MockEngine/실서버의 진행과 미실행은 [연동 상태](server-integration-status.md)에서 분리한다.


## Fake 상태 저장소와 계정 경쟁

> 2026-10-07 Task 5 구현. Fake 공개 저장소는 ITEM-01 Create·ITEM-03 Get과 시드 조회이며, mutation wire API는 후속 범위다.

`FakeStore(session, clock, ids)`가 owner별 상품·submission key·재분석 attempt·분석 generation을 보관하고 모든 비즈니스 규칙을 적용한다. `FakeItemRepository`, `FakeCatalogRepository`, `FakeControls`는 이를 위임한다. 개발 세션은 먼저 계정을 바꾸고(C3부터 `FakeAuthFacade`의 restore·signIn이 internal `MutableAuthSession.changeAccount`를 부른다) 그다음 `store.seed`로 현재 owner namespace를 초기화한다. seed 자체도 같은 session gate를 통과하며, 미인증이면 실패한다. 재초기화로 사용자 변경을 덮어쓰지 않는다.

요청 시작의 `SessionSnapshot`을 보관하고 주입한 delay를 gate 밖에서 실행한다. 이후 `AuthSession.withCurrent` → Store Mutex 순서로 commit하며, 결과 공개 직전 snapshot도 비교한다. A→B와 A→logout→A 모두 이전 generation의 응답과 쓰기를 SESSION_CHANGED로 거절한다. `failNext`/`delayNext`는 다음 한 요청에만 적용하고 coroutine test scheduler로 실제 지연·취소 경계를 검증할 수 있다. 자동 분석·wall-clock 타이머는 없다.

생성은 PROCESSING·version 1·analysisGeneration 1이다. owner와 submission UUID가 같은 재전송은 원본 URL 문자열을 비교하고, 최초 clientCreatedAt 및 최신 snapshot을 반환한다. 삭제는 version과 무관하고 반복 삭제도 성공한다. GET은 삭제 항목을 숨기지만 생성 key 재전송은 tombstone을 반환한다. 최종 분석·사용자 변경·삭제는 version을 증가시키며, 일반 편집·직접 보완·검토는 expectedVersion을 비교한다.

2026-10-09 연동 보완부터 생성 전 URL·공유 시각을 검사한다. HTTP scheme은 대소문자 무관하게 판정하되 원본 URL은 보존하며, 2048 UTF-16 길이·UTF-8 표현 가능성·URI host·localhost/loopback을 확인한다. 공유 시각은 UTC year 1..9999만 받고 microsecond로 절삭한다. 실패는 key를 소비하지 않는다. Android는 Java URI, iOS는 Foundation의 자동 보정을 막는 원문 검사와 숫자 IPv6 파싱(`AI_NUMERICHOST`, DNS 없음)을 사용한다. 이는 생성 시점 입력 검사이며 extraction의 DNS·SSRF 정책을 대체하지 않는다. 두 parser의 모든 RFC URI 동작이 동일하다는 보장은 하지 않고 공통 계약 corpus로 지원 경계를 검증한다.

Fake 전용 `Patch.Unchanged`/`Patch.Set(null)`은 생략과 명시적 삭제를 구별한다. 직접 보완은 이름·카테고리를 요구하고 원래 analysis status/failureCode를 유지하며 CONFIRMED·manualCompletionAt을 기록한다. 검토 CONFIRM/DEFER 이후 검토를 다시 열지 않는다. 같은 재분석 attempt는 generation을 한 번만 증가시키며 최신 상태를 재전송한다. 이전 generation·완료된 generation·삭제 후 분석 결과는 무시한다.

최종 분석 반영은 서버 `AnalysisResultRepository`의 병합 규칙을 따른다. 출처가 USER인 이름·카테고리와 CONFIRMED/DEFERRED 검토는 유지한다. READY는 AI 이름을 새 값으로 바꾸고, 그 밖의 결과는 비어 있는 이름만 채운다. READY에는 반영 후 category가 있어야 하며, category가 없으면 이유가 없을 때 EXTRACTION_UNRESOLVED를 넣는다. 검토 PENDING은 이름과 category가 모두 있고 category가 확인 전 AI 값일 때만 설정한다. 목적·이미지·user override 목록은 Fake 분석 결과에 없어 반영하지 않는다.

상품 ID와 submission key는 UUID 정규 소문자 문자열로 저장·조회한다. 시드와 모든 상품 연산이 같은 정규화를 거치므로 플랫폼 생성기가 대문자 UUID(NSUUID)를 만들어도 같은 상품을 가리킨다. `BoardSeeds`도 생성 ID를 정규화한다. UUID가 아닌 상품 ID는 조회와 개발용 제어 모두 `VALIDATION INVALID_WISHLIST_ITEM_ID`다.

host/Native에서 공통 계약 7개와 Fake 집중 테스트 19개를 실제 실행했다(기존 55개 포함 각 81개, 실패·오류·skipped 0). static simulator framework 링크도 확인했다. Remote HTTP 상태·서버 SSRF/URL 정규화·새 Fake API의 Swift 호출 동작은 이 검증 범위에 포함하지 않는다. 구현과 wire 공개 상태는 [서버 연동 상태](server-integration-status.md)에서 구분한다.

## transport·인증 재시도·오류 envelope

> 2026-10-07 Task 6a 구현. B1 Remote repository(ITEM-01·03)는 이 transport 위에 Task 6b에서 만든다. 아래 타입은 모두 Kotlin `internal`이라 Swift framework header에 Ktor 타입이 노출되지 않는다(`Shared.h`에서 확인).

- **구성:** `CallbackAuthTokenProvider(session, source)`가 `PlatformTokenSource` callback을 `AuthTokenProvider.getToken(snapshot, forceRefresh)` suspend 호출로 바꾼다. 첫 callback만 채택하고 늦은·중복 callback은 무시한다. 호출 취소 시 `TokenRequest.cancel()`을 정확히 한 번 호출하고 `CancellationException`을 전파한다. token은 캐시하지 않으며 token 대기는 session gate 밖에서 한다. `AuthenticatedTransport(session, tokens, client, baseUrl).execute(snapshot, apiId, buildRequest)`는 Kotlin 전용이며 성공은 2xx `HttpResponse`, 그 외는 `ClientResult.Failure`다. Ktor Auth/Bearer plugin은 token cache가 session guard를 우회하므로 쓰지 않는다.
- **인증 대상:** 요청 URL이 주입한 base URL과 scheme·host·port가 같고 경로가 `/v1` 또는 `/v1/...`일 때만 `Authorization: Bearer`를 붙이고 token을 요청한다. 그 밖의 URL(다른 origin, `/v10`, `/healthz` 등)은 token 요청 없이 익명으로 보낸다.
- **재시도·stale 검사:** 401은 `forceRefresh=true`로 token을 한 번만 다시 받아 같은 URL·body·`Idempotency-Key`로 한 번 재전송한다(요청 builder는 한 번만 실행하고 시도마다 `takeFrom`으로 복사하므로 caller가 key를 생성해도 두 시도가 byte 단위로 같다. body는 text/bytes처럼 재전송 가능해야 한다). 두 번째 401, token 없음, refresh 실패는 `UNAUTHENTICATED`(플랫폼 errorCode는 `code`에 보존)다. 시작 전·token 완료 후·첫 전송 전·401 재전송 전·반환 직전에 `session.state.value == snapshot`을 비교해 다르면 `SESSION_CHANGED`로 끝내고 옛 body를 새 계정 token으로 보내지 않는다. transport는 네트워크 실패·5xx를 재전송하지 않는다(로컬 공유의 재전송은 전송 조정기의 재시도 타이머가 맡는다, 아래). OkHttp native `retryOnConnectionFailure`(끊긴 keep-alive 복구)는 true로 유지한다.
- **오류 매핑(`ApiErrorMapper`):** 401 UNAUTHENTICATED, 404 NOT_FOUND, 409 CONFLICT, 400·422 VALIDATION, 429 RATE_LIMITED(`Retry-After` 정수 초만, HTTP-date·음수는 null), 5xx SERVER, 3xx와 그 밖의 예상 밖 상태(403 포함) INVALID_RESPONSE. Ktor timeout(request/connect/socket)은 TIMEOUT, 그 밖의 연결·IO 예외는 NETWORK. `CancellationException`은 항상 전파한다. `error.code`·`error.requestId`를 읽고 requestId가 없거나 비어 있으면 `X-Request-ID`를 쓴다. JSON이 아니거나 모양이 틀린 body(error가 문자열, code가 숫자, details가 배열 등)는 예외 없이 HTTP 상태 kind와 `code=null`로 안전하게 처리한다. 알 수 없는 code는 상태 kind에 code를 그대로 싣는다.
- **currentVersion:** 위치는 `error.details.currentVersion`(JSON number)로 확정이다. 문자열·소수는 무시하고, B1 `IDEMPOTENCY_KEY_REUSED`는 항상 null이다. 어떤 후속 mutation code가 이 값을 싣는지는 매퍼에 `CONTRACT-PENDING(ITEM-04/ITEM-07/ITEM-08)`로 표시했고 지금은 그 code를 가리지 않고 있으면 읽는다.
- **엔진·redirect·timeout:** `platformHttpEngine()`은 Android OkHttp(`followRedirects(false)`, `followSslRedirects(false)`를 명시), iOS Darwin이다. Ktor client는 `followRedirects=false`, `expectSuccess=false`이며 3xx는 따라가지 않고 `INVALID_RESPONSE`다. timeout 시작 기본값은 request 30초·connect 10초·socket 30초이고 모든 요청에 적용됨을 MockEngine 요청의 capability로 확인했다. 실제 효과는 engine별이다. request timeout은 Ktor `HttpTimeout`이 engine과 무관하게 적용하고, OkHttp는 connect·socket도 지원한다. Darwin(3.4.3 소스 `TimeoutUtils.kt`)은 socket 값만 `NSURLRequest.timeoutInterval`로 쓰며 connect timeout은 별도로 적용하지 않는다.
- **redirect 검증 범위:** 실제 OkHttp는 Android host test(`OkHttpRedirectTest`)에서 MockWebServer 두 대(동적 port; 302·307·https로의 301)로 확인했다. redirect target 요청 수 0, bearer는 원 서버에만 도달한다. Darwin은 simulator 실행 없이 소스 검토만 했다. 3.4.3 기본 `KtorNSURLSessionDelegate`의 redirect callback이 `completionHandler(null)`로 따라가지 않으며, custom delegate를 추가하지 않는다. localhost 접근은 테스트 fixture 전용이고 production base URL 정책과 무관하다.

## 상품 DTO·mapper·Remote 계약

2026-10-09 연동 보완에서는 token·첫 전송·401 재전송의 실패 반환 전과 HTTP 오류 body 처리 후에도 전체 session snapshot을 확인한다. Remote의 성공 body 읽기 실패도 같은 검사를 적용하며, 계정이 그대로이면 원래 오류를 반환하고 CancellationException은 전파한다. 잘못된 UTF-16 URL은 TextContent를 만들기 전 VALIDATION으로 반환한다. 공통 계약은 Fake/Remote 각각 17개이며 Mock fixture도 UUID 형식·생성 입력·시각 정밀도를 반영한다([연동 검사와 수정](../../history/architecture/client/client-server-integration-audit-2026-10-09.md#후속-수정-bugfixclient-server-contract)).

> 2026-10-07 Task 6b 구현. fixture 기준은 서버 develop `1c6d949`(`WishlistItemDtos.kt`·`WishlistItemViewMapper.kt`·`DecimalJsonSerializer.kt`·`CategoryDtos.kt`)이며 손으로 옮겼다. Fake·evaluator로 정답을 만들지 않는다. 모두 Kotlin `internal`이다.

- **DTO:** `WishlistItemDto`의 enum은 전부 raw 문자열이고 가격은 `JsonElement`다. 누락된 필수 필드·잘못된 JSON 타입(version이 `"2"` 문자열인 경우 포함)은 디코딩 실패이며 추가 필드는 무시한다.
- **mapper 규칙:** `mapItem`/`parseItem`은 예외를 던지지 않는다(취소 제외). 모델 `require`(version>0, category id와 missingReason 동시 존재 금지)와 모든 Instant·가격 파싱을 모델 생성 전에 검사하고 실패는 `INVALID_RESPONSE`다. `requiredAction`/`allowedActions`는 서버 값을 쓰고 `evaluateItem`은 Remote에서 쓰지 않는다. 필드별 해석: lifecycleStatus가 모르는 값이면 단건 `INVALID_RESPONSE`, review/source/missingReason/analysis.status/requiredAction은 `UNKNOWN`. 모르는 allowedActions는 버린다.
- **UNKNOWN 처리:** 설명용 UNKNOWN(review·source·missingReason)은 서버가 준 known action을 유지한다. 분기용 UNKNOWN(analysis.status 또는 requiredAction)은 `sanitizeAllowedActions`로 서버 목록에 있는 DELETE만 남기고, 서버가 DELETE를 주지 않았으면 빈 set이다. `failureCode`는 알 수 없는 값도 원문 그대로 보관한다(일반 안내 문구 매핑은 표시 계층의 후속 일이다).
- **가격 reader:** `readPrice`는 읽기 전용이다. JSON number 원문을 `DecimalAmount.parseOrNull`로 바로 파싱해 정밀도를 잃지 않는다. 없음·null은 가격 없음, JSON 문자열·boolean·배열/객체·지수 표기는 `INVALID_RESPONSE`다. 금액 serialize는 하지 않는다.
- **Remote:** `RemoteItemRepository(session, transport)`가 ITEM-01(`POST /v1/wishlist-items`, `Idempotency-Key`=submission UUID, 원본 URL 문자열과 선택 clientCreatedAt body; 201·replay 200 모두 성공)과 ITEM-03(`GET /v1/wishlist-items/{id}`, id는 path segment 하나로 인코딩)을 구현한다. 호출 시작에 snapshot을 잡아 transport에 넘기고 반환 직전 다시 비교해 SESSION_CHANGED를 낸다. 계정이 없으면 요청 없이 `UNAUTHENTICATED`다.
- **공통 계약:** `RemoteItemRepositoryContractTest`가 Task 4의 `RepositoryContractTest` 7개 시나리오를 그대로 실행한다. fixture는 MockEngine 위의 테스트 전용 `ScriptedItemServer`(Bearer token으로 owner 구분, owner별 submission key 맵, 손으로 쓴 서버 JSON)이며 `completeAnalysis`/`deleteItem`은 저장 JSON 상태만 바꾼다. A→B와 A→로그아웃→A의 지연 응답 거절은 Fake(`FakeItemRepositoryTest`)와 Remote(`RemoteItemRepositoryTest`) 양쪽에서 검증한다. 후속 mutation의 검증은 Fake 규칙 테스트 수준이며 실서버는 실행하지 않았다.
- **transport 보완(6a 리뷰):** 요청 builder를 한 번만 실행해 재전송 key·body를 동일하게 보장, 요청 취소가 IO 오류로 나타나도 NETWORK가 아니라 취소로 전파(`ensureActive`), token provider가 session을 검사하지 않아도 transport 자체의 stale 검사가 SESSION_CHANGED를 낸다.

## 로컬 저장소(SQLDelight)·캐시 decorator

> 2026-10-07 Task 7 구현. D7 범위는 최소 schema·계정별 `LocalStore`·accept 원자성·GET 캐시 동기화다. 다중 프로세스, pending 전송, window/settings는 제외한다. token은 저장하지 않는다.

- **모듈:** SQLDelight 2.4.1 plugin은 별도 `:localdb` 모듈에만 적용한다. 생성 코드(`WishlistDatabase`·query·row 타입)는 public만 가능해서 `:shared`에 두면 ObjC header에 노출되기 때문이다. `:shared`는 이를 `implementation`으로만 쓰고 `SqlLocalStore`·`CachedGetItemRepository`·`DriverFactory`는 `internal`이다. 링크한 `Shared.h`에서 SQLDelight/SqlLocalStore 계열 심볼 0건을 확인했다. plugin이 `:localdb`에 있으므로 native binary의 `-lsqlite3`는 `:shared` iOS binary에서 직접 지정한다. 공개 면은 `repository/LocalStore`뿐이다.
- **schema v2(`Wishlist.sq`, C3 Task 1·C3-D7):** 현재 schema 버전은 2다.
  - `local_submission`: UUID `client_submission_id` PK, `source_url`, `shared_at_us`(epoch µs 정수), nullable `account_binding`, `status`(`PENDING`/`SUBMITTING`/`FAILED`), `retry_after_us`, `ClientError` 분해 컬럼. 대기 목록은 `(shared_at_us, client_submission_id)` 정수 정렬이고 µs 미만은 저장 때 절삭한다(서버 정밀도와 같음). 이 빌드가 모르는 `status`는 PENDING, 모르는 `error_kind`는 오류 없음으로 읽어(새 빌드의 값이나 v1 migration이 넘긴 값) 행 하나 때문에 큐 전체가 `LOCAL_STORE_FAILURE`가 되지 않는다(3차 리뷰).
  - `app_state(key, value)`: 계정과 무관한 기기 상태(`auth.account`, `onboarding.login.seen`).
  - `item_cache`: C2와 같다. PK `(account_id, item_id)`, `version`, 상품·카테고리·목적·분석 상태 컬럼 평탄화, 가격은 `DecimalAmount.canonical` text, Instant는 ISO text, `allowed_actions`는 정렬된 쉼표 text. 조건부 쓰기는 `version <= ?` 삭제뿐이다.
  - **v1→v2 migration(`1.sqm`):** v1 `local_submission`은 `created_at` ISO text와 `server_item_id`를 가졌다. migration은 ISO text를 SQLite `strftime`으로 바꾸므로 **ms 정밀도까지만 보존**한다(v1 데이터는 개발 기기에만 있어 허용, C2 v1이 ms 미만을 쓰지 않았다는 근거는 없다). v1 `SUBMITTING`·`ACCEPTED`는 `PENDING`으로 바꿔 같은 key 재전송으로 복구하고 `server_item_id`는 버린다. `SchemaMigrationTest`가 같은 초 안의 순서와 오류 컬럼 보존을 검증한다(Review Focus 5).
- **계정 규칙:** 캐시 key는 (accountId, itemId)다. 같은 계정 재로그인은 캐시 행을 유지하되 이전 snapshot의 쓰기는 `SESSION_CHANGED`로 거절한다. `pending()`은 현재 계정 귀속분+미귀속분(로그아웃 상태는 미귀속만), `saveSubmission`은 binding이 null이거나 현재 계정일 때만 허용하고 나머지는 `VALIDATION/ACCOUNT_BINDING_MISMATCH`다. 같은 key를 다시 저장하면 기존 행을 그대로 두며 binding을 바꾸지 않는다(C3 Task 1부터 미귀속→계정 귀속은 `prepareFlush`에서만 일어난다). 예외로, 이미 귀속된 행에 다른 binding으로 다시 저장하면 같은 URL이어도 `ACCOUNT_BINDING_MISMATCH`다. 현재 계정에 귀속된 행에 binding null로 다시 저장하는 경우도 여기에 해당한다. `accept`는 pending이 snapshot 계정에 귀속된 경우에만 받는다(미귀속·타 계정은 같은 code).
- **transaction 계약:** 계정에 의존하는 연산은 session gate(`withCurrent`) → DB transaction 순서이며(계정과 무관한 `importSubmission`·`readAppState`·`writeAppState`는 gate 없이 DB만 쓴다) gate 안에는 짧은 DB commit만 둔다(네트워크·delay 없음). `accept`는 한 transaction에서 캐시 upsert(또는 DELETED replay면 tombstone version 이하 캐시 삭제)와 pending 삭제를 수행하고, 중간 오류는 둘 다 rollback한다. `accept`의 upsert는 낮은·같은 version을 건너뛰고 더 높은 version만 교체한다. GET 결과(`upsertFromGet`)는 같은 version도 덮어쓴다(C4, 표시 metadata 갱신). `removeCachedItem`은 `throughVersion` 이하만 지우고 `clearCurrentCache`는 현재 계정 캐시만 지우며 pending은 보존한다. DB/driver 예외는 `UNAVAILABLE/LOCAL_STORE_FAILURE`로 바꾸고 취소는 항상 전파한다. rollback 오류 주입은 `SqlLocalStore`의 internal 생성자 hook(테스트 전용)이다.
- **C3 저장 계약 추가(Task 1):** `saveSubmission`·`importSubmission`은 key 가드를 공유한다. 새 key는 `INSERT OR IGNORE`, 같은 key·같은 URL은 기존 행 유지(no-op Success, 상태·binding 그대로), 같은 key·다른 URL은 `CONFLICT/SUBMISSION_KEY_REUSED`다. `saveSubmission`은 현재 계정 기준 binding 규칙(null 또는 현재 계정, 기존 binding과 다르면 `ACCOUNT_BINDING_MISMATCH`)을 유지한다. 그래서 현재 계정에 이미 귀속된 행에 같은 key·같은 URL을 binding null로 다시 저장하면 no-op이 아니라 `ACCOUNT_BINDING_MISMATCH`다. 그리고 `importSubmission`(iOS inbox)은 공유 시점 binding을 그대로 받으며 session gate를 거치지 않는다. `prepareFlush(snapshot)`는 한 transaction에서 그 계정(과 미귀속)의 `SUBMITTING`→`PENDING`, 미귀속→그 계정 binding, 그 계정 전체 대기 목록 반환을 한다. `markSubmission`은 snapshot 계정에 묶인 행만 바꾼다(미귀속·다른 계정은 `ACCOUNT_BINDING_MISMATCH`, 없으면 `NOT_FOUND/SUBMISSION_NOT_FOUND`). `accept`는 `Uuid.parse`로 `item.clientSubmissionId`와 key를 대소문자 무관 비교해 다르면(또는 UUID가 아니면) `VALIDATION/SUBMISSION_ITEM_MISMATCH`로 아무것도 쓰지 않는다. `deleteSubmission(snapshot, id)`(C4 Task 3)는 계정 없이 도는 `gated(snapshot)`에서 한 transaction으로 행을 읽고 판정한다. 로그인이면 그 계정 또는 미귀속 행, 비로그인이면 미귀속 행만 지운다. `PENDING`·`FAILED`만 지우고 `SUBMITTING`은 `CONFLICT/SUBMISSION_IN_FLIGHT`, 없거나 다른 binding이면 `NOT_FOUND/SUBMISSION_NOT_FOUND`이며 key는 대소문자 무관이다. `SubmissionCoordinator.deleteLocal`이 이를 부르고 성공하면 바로 view를 게시한다. `processingItems`는 그 계정 캐시의 `ACTIVE`+`PROCESSING`만, `readAppState`·`writeAppState`(null=삭제)는 계정과 무관한 기기 상태다.
- **decorator 계약:** `CachedGetItemRepository(delegate, localStore, session)`는 snapshot→cache read(version 관찰)→snapshot 확인→delegate→cache write→동일 snapshot 확인→반환 순서다. 성공은 upsert, `NOT_FOUND`는 관찰한 version 이하만 제거(캐시가 없었으면 no-op)해 늦은 404가 새 version을 지우지 않는다. 일반 오류는 캐시를 유지한다. 반환은 항상 delegate 응답이라 같은 version 캐시를 건너뛰어도 최신 표시명을 받는다. 캐시 read/write 실패는 ClientError로 반환하고, 계정/세대가 바뀌면 결과와 commit을 거절한다. 로그아웃 상태에서는 캐시 없이 delegate 결과를 그대로 반환한다. Presenter는 `GetItemRepository`만 소비한다.
- **driver·검증 범위:** Android는 `AndroidSqliteDriver`(앱 sandbox, `DriverFactory(context)`), iOS는 `NativeSqliteDriver`다. 동작 suite는 같은 commonTest를 JDBC SQLite(androidHostTest, 임시 파일)와 Native SQLite(iosSimulatorArm64Test, 임시 파일)에서 `expect` 테스트 driver factory로 실행하며 close/reopen을 검증한다. Android Context driver는 C2에서 컴파일만 확인했고, C3 Task 5 에뮬레이터 smoke(API 36)에서 공유 → `am force-stop` → 재실행 뒤 대기 줄이 남는 것으로 실제 `wishlist.db` 동작을 확인했다. v1→v2 migration을 Android 기기 driver로 실행해 보지는 않았다(JDBC·Native에서만 검증).

## API별 backend·SharedRuntime 조립

> 2026-10-07 Task 8 구현. Koin 4.2.2(`koin-core`, Task 1 고정 버전)를 runtime마다 격리된 `koinApplication { }`으로 쓰고 전역 `startKoin`은 쓰지 않는다. 모든 DI·SQLDelight·Ktor 타입은 Kotlin `internal`이다.

- **명시적 binding:** `RepositoryBindings(buildMode, backends: Map<ApiId, Backend>)`는 생성 시 검증한다. 37개 API 전부를 지정해야 하고(누락은 `IllegalArgumentException`), RELEASE의 FAKE는 하나라도 오류다. FAKE·REMOTE는 구현이 있는 ITEM-01·03에만 허용하고, 나머지는 명시적 UNAVAILABLE이어야 한다(미구현 REMOTE뿐 아니라 미구현 FAKE도 구성 오류). `RemoteConfig(baseUrl, PlatformTokenSource)`는 REMOTE binding이 있을 때만, 그리고 그때는 반드시 넘긴다(어느 방향이든 어긋나면 조립 오류).
- **앱이 넘기는 값(C2):** DEBUG는 ITEM-01·03만 FAKE, 나머지 35개 UNAVAILABLE. RELEASE는 37개 모두 UNAVAILABLE. 두 앱 모두 remote config가 없다. REMOTE(ITEM-01·03)는 MockEngine 테스트에서만 조립한다.
- **graph:** runtime 하나에 `MutableAuthSession` 하나를 두고 Fake store·SQL 저장소·token adapter·transport·Remote가 모두 그 session을 받는다. Fake 부품은 DEBUG에만 있고(RELEASE graph에는 `FakeStore` 정의가 없다), HTTP 부품은 REMOTE가 있을 때만 있다. ITEM-01/03 delegate는 binding대로 Fake·Remote·`UnavailableItemRepository` 중 하나이며, 테스트 helper `resolvedBackend`는 binding이 아니라 graph에 실제 연결된 delegate를 확인한다.
- **facade:** `createItemRepository()`(ITEM-01), `getItemRepository()`(ITEM-03), `catalogRepository()`, `localStore()`는 구체 accessor다. Get facade는 선택한 delegate를 `CachedGetItemRepository`로 정확히 한 번 감싼다. UNAVAILABLE delegate의 오류(`UNAVAILABLE/API_UNAVAILABLE`)는 일반 오류이므로 캐시를 유지한다. `catalogRepository()`는 DEBUG에서만 seed 조회(Fake)이고 RELEASE에서는 UNAVAILABLE이다. 이는 CAT/PUR/ITEM-02 wire API의 Fake 완료가 아니다.
- **ready·debug bootstrap:** 모든 facade 요청은 `ready`가 false면 `UNAVAILABLE/RUNTIME_NOT_READY`다. RELEASE는 조립 직후 ready=true이고 `startDebugSession()` 호출은 오류다. DEBUG는 로그인 전(`accountId == null`)으로 시작하고, 앱의 `DebugSessionBootstrap`이 `startDebugSession()`을 부르면 runtime scope가 `FakeAuthFacade.restore()`(저장 계정 복원 → 그 계정 namespace에 `BoardSeeds` 주입, 아래 인증 facade 절) 뒤 ready=true를 게시한다(중복 호출은 무시). 저장된 계정이 없으면 seed 없이 ready다. C3 Task 1부터 seed 실패나 예외도 ready=true를 게시하고 원인을 공개 `bootstrapFailure: StateFlow<ClientError?>`에 둔다(실패 결과면 그 error, 예외면 `UNAVAILABLE/BOOTSTRAP_FAILURE`; 같은 처리를 하는 `CoroutineExceptionHandler`는 bootstrap launch에만 달려 있어 runtime scope의 다른 job 실패는 bootstrap 실패로 보고되지 않는다). seed 항목의 `createdAt`은 보드 순서대로 1분씩 앞서므로 seed 목록은 무작위 UUID와 무관하게 l1..l8 순서다.
- **AuthFacade:** `runtime.auth()`의 구현과 순서는 아래 [인증 facade](#인증-facadeauthfacade-c3) 절에 있다.
- **자원 수명:** HTTP engine은 처음 필요한 facade를 얻을 때 연다. SQL driver는 C3 Task 1부터 `LazyDriver`가 store의 첫 실제 사용 때 `RuntimeDispatchers.io`에서 한 번만 연다(facade 조회만으로는 열지 않으며 RELEASE의 `getItemRepository()`도 열지 않는다). Android `DriverFactory`는 `AndroidSqliteDriver`가 파일을 첫 statement 때 여는 점 때문에 생성 직후 `PRAGMA user_version`을 읽어 그 io 호출 안에서 열고 migration한다. driver는 실제로 열렸을 때만 `ResourceRegistry`에 등록한다. graph 조회, debug ready 게시, 그리고 `SqlLocalStore`의 모든 DB 작업은 lock 없는 close guard(`CloseGuard`, 사용 중 수 + closing 상태를 한 StateFlow에서 CAS)의 사용자다. DB 작업은 store 안의 `leased` 한 곳에서 guard를 `StoreLease`로 잡는다: `enter()` → (첫 driver open) → session gate → SQL → gate 해제 → `exit()`(취소돼도 finally). lease는 기다리지 않는 계수기일 뿐 lock이 아니므로 lock 순서(session gate → DB transaction)에 새 간선을 만들지 않고, 정리는 session gate 밖에서만 돈다. lease가 store 안에 있으므로 gated facade를 거치지 않고 graph의 store를 직접 쓰는 `CachedGetItemRepository`·`FakeAuthFacade`도 같은 보호를 받는다. `close()`는 어느 스레드에서든 한 번만 동작하고 기다리지 않는다. 즉시 ready=false, 새 graph 조회와 새 DB 작업 거절(DB를 건드리지 않고 `UNAVAILABLE/RUNTIME_NOT_READY`), runtime scope 취소를 한다. 실제 정리(만든 자원만 생성 역순으로 닫기, HttpClient는 넘겨받은 engine을 닫지 않으므로 둘 다 닫음 → Koin 종료 → ready=false)는 이미 진행 중인 graph 조회·ready 게시·DB 작업(첫 driver open 포함)이 모두 끝난 뒤 정확히 한 번, 마지막으로 나간 호출의 스레드(io 스레드일 수 있음)에서 실행된다. 그래서 닫힌 Koin을 조회하거나, 실행 중인 SQLite 호출 밑에서 driver가 닫히거나(C3 검증 중 iOS XCTest의 `selectItem` SIGSEGV 원인, Task 7c), close 뒤 ready가 true로 남지 않는다. close가 기다리지 않는 것은 진행 중인 HTTP 요청과 store 밖의 호출자 작업이다. 진행 중인 작업에서 close 뒤에 시작하는 다음 DB 단계(예: GET 뒤 캐시 쓰기)는 `RUNTIME_NOT_READY`로 끝난다. driver 등록 직후의 closed-registry 검사는 lease 밖 open이 없으므로 backstop일 뿐이다. close 이후 facade는 graph를 다시 열지 않고 `RUNTIME_NOT_READY`를 반환한다. `RuntimeCloseLeaseTest`가 실제 스레드 io dispatcher에서 driver 안에 멈춘 query(LocalStore 경로·캐시 GET 경로)와 close를 경합시켜 driver close가 query 뒤에 일어나는지, close 뒤 graph store 호출이 driver를 열지 않고 거절되는지 Android host·iOS simulator에서 검증한다. 닫기 횟수와 경합은 internal test seam(`PlatformResources`, bootstrap 게시 직전 hook)으로 검증한다.
- **공개 면:** 진입점은 `SharedRuntimeFactory.create(context, bindings, remote)`(androidMain)와 `SharedRuntimeFactory.shared.create(bindings:remote:)`(iosMain)이고, 공개 타입은 `SharedRuntime`·`RepositoryBindings`·`RemoteConfig`·`Backend`·`ClientBuildMode`와 기존 repository interface다. 링크한 debug simulator·release device `Shared.h`에서 Koin/Ktor/SQLDelight·HttpClient·SqlDriver·내부 DI 타입 0건을 확인했다. Swift에서는 SKIE가 `RepositoryBindings(buildMode:backends:)`의 map을 `[ApiId: Backend]`로, `ready`를 `for await` 가능한 Flow로 노출한다(RELEASE 상수는 Swift에서 `.theRelease`).
- **static framework 링크:** runtime factory가 Native SQLite driver를 참조하므로 iOS 앱 target은 `-lsqlite3`를 직접 링크한다(static `Shared.framework`의 linker 옵션은 소비자에게 전달되지 않는다).
- **남은 점:** `SqlLocalStore`는 DB I/O를 호출자 dispatcher에서 실행한다. Presenter(`itemDetailPresenter()`·`accountPresenter()`·`homePresenter()`)와 `SubmissionCoordinator`는 runtime이 `RuntimeDispatchers.io`를 주입해 UI 스레드 밖에서 실행한다. facade를 직접 부르는 다른 호출자는 호출 측 dispatcher를 따른다.

## 인증 facade(AuthFacade, C3)

> 2026-10-07 C3 Task 2(C3-D2). 실제 Firebase·Apple·Google 연결은 "인증 연결" 단계에서 같은 `AuthFacade` 뒤에 붙인다.

- **공개 면:** `runtime.auth()`는 `account`/`restored` StateFlow, `signIn(provider)`/`signOut()`, `hasSeenFirstRunLogin()`/`markFirstRunLoginSeen()`을 제공한다. `MutableAuthSession`은 `internal`이라 앱 코드는 `changeAccount`를 호출할 수 없다(공개 `SharedRuntime.session`은 읽기 전용 `AuthSession`, `Shared.h`에 `MutableAuthSession` 0건).
- **구현 선택:** DEBUG는 `FakeAuthFacade`(ready 게이트를 거침), RELEASE·close 뒤는 `UnavailableAuthFacade`다. 후자는 restored=true, account=null, signIn=`UNAVAILABLE`이고 `hasSeenFirstRunLogin()`=true라 실제 인증 전까지 첫 실행 로그인 안내를 숨긴다(Ruling 8). RELEASE도 로그인 전 로컬 공유 저장은 동작한다.
- **상태 저장:** app_state 키 `auth.account`(`<PROVIDER>|<accountId>|<email>`)와 `onboarding.login.seen`(`1`). fake 계정은 GOOGLE `fake-google-0001`/`user@example.com`, APPLE `fake-apple-0001`/`apple@example.com`이다(C3-D5 i).
- **순서:** `restore`·`signIn`·`signOut`은 하나의 Mutex로 직렬화한다(이 락은 store/session gate보다 먼저 잡는다).
  - restore: 저장 계정 읽기 → 깨진 값은 삭제 후 로그아웃 상태 → `changeAccount` → 그 namespace seed → ready 게시 직후 `restored=true`. 그래서 `restored`를 본 호출자는 ready 게이트에 거절당하지 않는다.
  - signIn: (로그인 상태면 먼저 signOut 경로) → 계정 저장 → `changeAccount` → 그 namespace seed → `account` 게시 → `onSignedIn` 콜백. runtime이 콜백을 `submissions().requestFlush(SIGNED_IN)`으로 연결한다(순환 의존을 피하려 DI에서 람다로 연결).
  - signOut: `clearCurrentCache()`(미전송 submission은 보존·숨김, C3-D5 d) → 저장 계정 삭제 → `changeAccount(null)`.
- **실패:** seed 실패·예외는 signIn 실패가 아니다(signIn에서는 무시, 계정은 로그인 상태 유지). restore 중 seed·읽기 실패는 계정을 유지한 채 `bootstrapFailure`(`UNAVAILABLE/BOOTSTRAP_FAILURE`)로 보고한다.
- **검증:** `AuthFacadeTest`(복원·순서 고정·직렬화·seed 예외·RELEASE facade)와 `SharedModulesTest`(로그인 전 시작, ready 전 복원)를 Android host·iOS simulator에서 실행한다.

## 공유 수신·전송 조정기(SubmissionCoordinator)

> 2026-10-07 C3 Task 3 구현(C3-D4·D6·D8·D9). 패키지 `submission/`, 공유 글 규칙은 `domain/ShareTextParser`·`domain/DisplayFormat`. 공유 수신 방식(C3-D1, iOS inbox·Android 즉시 전송)은 [ADR-030](../../history/architecture/client/ADR-030-share-receipt-mode.md).

- **공개 면:** `SharedRuntime.submissions()`가 runtime당 하나의 `SubmissionCoordinator`를 처음 쓸 때 만든다(gated store·ITEM-01·ITEM-03 facade, runtime scope, io dispatcher). `view: StateFlow<SubmissionView(accountId, local, processing)?>`(ready 뒤 첫 게시 전에는 null), `receiveShared(text, online, defer): ShareCardKind`(Android), `importInbox(records): InboxImportResult`(iOS inbox), `requestFlush()`(fire-and-forget), `refresh()`(당겨서 새로고침·foreground가 기다림). 둘 다 이유 인자를 받지 않는다(PR #12 2차 리뷰에서 쓰이지 않던 `FlushTrigger`와 `SubmissionView.flushing`을 지웠다). Kotlin internal `refreshes: StateFlow<Long>`은 끝난 refresh 실행 수다(부른 쪽·로그인 여부와 관계없이 실행마다 1 증가, `refresh` 호출자가 돌아오기 전에 증가). `ShareCardKind`는 `SAVED·LOCAL·OFFLINE·INVALID·STORE_FAILED·DEFERRED`이고 iOS 확장의 `SAVED_OPEN_APP`은 Swift enum에만 있다(확장은 Shared를 링크하지 않는다). 앱 수준 실행·foreground 신호는 `refresh()`를 부른다. HomePresenter는 `view`의 local 행과 `refreshes` 증가를 구독하고, 서버 쪽 할 일은 C7부터 HOME-01로 읽는다(아래 C7 절).
- **공유 글 parser:** `(?i)https?://[^\s<>"'　]+`의 첫 매치에서 끝의 `.,;:!?`와 짝 없는 `) ] } 」 』`를 반복 제거하고(괄호 수는 한 번 세고 지울 때마다 고쳐 선형이다. 3차 리뷰 전에는 지울 때마다 다시 세어 닫는 괄호가 수만 개면 확장 main thread가 멈췄다. 패턴이 이미 `<>"'`를 빼므로 따옴표·`>` 규칙은 두지 않는다. Swift와 같은 표), host(`ShareTextParser.hostOf`: authority에서 userinfo와 port를 뺀 값, `DisplayFormat.host`도 같은 함수를 쓴다)가 비면 `NoLink`(`https://@/x`), UTF-16 길이 2048 초과면 `TooLong`이다. 대소문자·percent-encoding은 그대로 둔다. Swift extractor(Task 6)와 같은 벡터 표로 검증한다. `DisplayFormat.host`는 소문자·`www.` 제거(host가 없으면 앞 40자), `relative(from, now, utcOffsetSeconds: (Instant) -> Int)`는 1분 미만(미래 포함) `JustNow`, 그다음 달력 날짜 차이(≥2 `Days`, 1 `Yesterday`)가 경과 시간보다 우선하고, 같은 날이면 `Minutes`/`Hours`다. kotlinx-datetime 없이 플랫폼이 준 시각별 UTC offset으로 날짜를 계산한다. `from`의 날짜는 `utcOffsetSeconds(from)`, `now`의 날짜는 `utcOffsetSeconds(now)`로 읽어 서머타임 전환이 사이에 있어도 날짜가 밀리지 않는다.
- **수신:** 링크가 없거나 너무 길면 저장 없이 `INVALID`. 그 밖에는 ready를 최대 1500ms 기다리고(넘거나 runtime이 닫혔거나 저장이 실패하면 아래 `defer`) 새 key(`ids.newId()`)·`sharedAt = clock.now()`·현재 계정 binding으로 저장한다. binding null → `LOCAL`, 로그인+online → `SAVED` 후 `requestFlush()`, 로그인+offline → `OFFLINE`. **defer(3차 리뷰, 2026-10-09 사용자 확정):** 1500ms 안에 저장하지 못하면 공유를 미귀속 `InboxRecord`(저장에 쓰려던 같은 key와 공유 시각. 저장이 commit된 뒤 실패로 보고돼도 다시 가져오면 같은 행이라 중복되지 않는다)로 만들어 호출자의 `defer`에 넘긴다. Android는 앱 파일 inbox(`ShareInbox`, `filesDir/share-inbox/<key>.share`)에 쓰고 `DEFERRED` 카드("위시리스트에 저장했어요 / 앱을 열면 정보를 가져와요")를 보인 뒤, ready가 되면 같은 `importInbox`로 가져와 flush를 요청한다(프로세스가 죽어도 다음 실행이 가져온다). `defer`가 실패해야 `STORE_FAILED`다. 미귀속이라 다음 flush가 그때 로그인한 계정에 귀속한다. 같은 글을 두 번 공유하면 key가 둘이다. **inbox import:** UUID가 아닌 key, 파싱 안 되는 `sharedAtIso`, 링크 없는 URL은 영구 오류로 `deletable`, 저장 성공과 같은 key·다른 URL(`CONFLICT`, 원래 행 유지)도 `deletable`, 그 밖의 store 실패는 `retained`다. import는 ready를 시간 제한 없이 기다린다(DEBUG cold start의 DB 열기·v1→v2 migration·복원·seed가 1500ms를 넘어도 inbox 전체가 미뤄지지 않는다). 그 전에 runtime이 닫히면 읽을 수 있는 record는 모두 `retained`로 돌아온다. 공유 수신의 1500ms 제한(Android 카드 시점)은 그대로이고 넘으면 위 defer다. 공유 시점 binding을 그대로 두며 같은 record를 다시 가져와도 no-op이다.
- **single-flight:** 모든 요청은 무제한 channel 하나로 들어가고 consumer coroutine 하나가 처리한다. consumer는 ready를 기다린 뒤 그때까지 쌓인 요청을 한 묶음으로 꺼내 한 번 실행하므로, 실행 중 들어온 요청 여러 개는 재실행 한 번이 된다. 묶음에 `refresh`가 있으면 refresh로 실행하고, `refresh` 호출자는 자기 요청이 들어간 묶음이 끝날 때 돌아온다(자주 불러도 안전). consumer는 ready가 된 뒤에야 요청을 꺼내므로 ready 전 요청은 channel에 남고, runtime close로 consumer가 끝나면 channel을 닫고 기다리는 호출자를 모두 풀어 준다(ready 전에 닫혀도 `refresh`가 돌아온다).
- **flush 순서:** session snapshot을 한 번 읽고 모든 store 호출에 넘긴다. 로그아웃이면 view만 갱신한다. `prepareFlush(snapshot)`(SUBMITTING→PENDING, 미귀속→이 계정, 한 commit)이 첫 POST보다 먼저다. 반환 목록의 `PENDING` 행을 `(sharedAt, key)` 순으로(429 대기 중이면 아무것도 보내지 않음, 아래): session이 바뀌었으면 중단 → `markSubmission(SUBMITTING)`(`NOT_FOUND`면 queue를 읽은 뒤 지워진 행이라 그 행만 건너뛰고 계속, 그 밖의 실패는 중단, C4 Task 3) → ITEM-01 `CreateItemCommand(key, url, sharedAt)`를 flush snapshot에 묶어 호출 → 성공이면 `accept`, 실패면 아래 표. ITEM-01은 Kotlin internal `SnapshotCreateItemRepository.create(command, expected)`로 부른다(Fake·Remote·gated·UNAVAILABLE 구현, 공개 `CreateItemRepository`는 그대로). 현재 session이 `expected`가 아니면 Fake는 owner 저장소를 건드리지 않고, Remote transport는 보내기 전·token 뒤에 거절해 `SESSION_CHANGED`다. 그래서 SUBMITTING commit과 POST 사이에 계정이 바뀌어도 A의 key·링크가 B의 token·namespace로 가지 않는다(SENDING 표시용 view 갱신은 이 구간에서 기다리지 않고 게시 요청만 남긴다). `accept`가 `SESSION_CHANGED`면 응답을 버리고 중단한다(행은 원래 binding의 SUBMITTING으로 남고 그 계정의 다음 `prepareFlush`가 PENDING으로 되돌려 같은 key로 재전송한다. 다른 계정의 reset·목록은 binding 조건 때문에 이 행을 건드리지 않는다). 다른 accept 실패는 오류를 기록하고 중단한다. refresh는 flush → DEBUG `beforeRefresh` → 캐시의 PROCESSING 항목마다 ITEM-03(캐시 decorator가 갱신) → view다. 조회 사이에 `requestFlush`가 들어와 있으면 다음 조회 전에 flush를 먼저 한다. 그래서 처리 중 항목이 많아도 새 공유는 조회 하나만 기다린다(`refreshLookupsStepAsideForANewShare`). 조회는 지금처럼 순서대로이며, 목록이 커지면 실서버 연결 때 목록 API나 제한 병렬을 다시 본다.
- **429와 재시도 타이머(PR #12 2차 리뷰):** 429는 행 하나가 아니라 그 계정 전체의 대기다. flush는 이 계정의 PENDING 중 `RATE_LIMITED` 오류와 아직 지나지 않은 `retryAfter`가 있는 행이 있으면 아무것도 보내지 않는다(`rateLimitHoldsEveryRowOfTheAccount`). ITEM-01의 서버 쪽 오류(SERVER·INVALID_RESPONSE·UNAVAILABLE·NOT_FOUND)는 한 flush에서 두 번째일 때 flush를 멈추고(서버가 내려가 있어도 시도마다 요청 둘, 서버가 늘 실패하는 행 하나가 뒤 행을 막지 않는다, `oneRowTheServerAlwaysFailsDoesNotHoldBackTheRest`) 행에 `retryAfter`를 둔다. 대기는 연속 실패마다 30초·60초·120초…로 두 배가 되어 15분에서 멈추고(조정기 메모리의 연속 ITEM-01 실패 수, 전송 하나가 받아들여지거나 계정이 바뀌면 0. 로컬 accept 실패는 세지 않는다), 이 값은 타이머 시각일 뿐 행을 막지 않아 그 전의 다른 계기도 다시 보낸다(`aServerThatStaysDownCostsTwoRequestsPerAttemptWithGrowingWaits`, `serverErrorIsResentByAnEarlierTriggerToo`). flush는 큐의 PENDING 행 전부(도중에 멈춰 닿지 않은 행 포함)와 이번에 기록한 실패의 `retryAfter` 중 지금보다 뒤인 가장 이른 시각으로 타이머 하나를 바꿔 걸고(runtime scope), 그 시각에 `requestFlush()`를 부른다. 큐를 읽지 못한 flush는 타이머를 건드리지 않는다. 429 대기는 최소 1초라(`Retry-After: 0` 포함) 타이머가 바로 다시 보내는 고리가 생기지 않는다(`retryAfterZeroWaitsASecondInsteadOfLooping`, `aFlushStoppedEarlyKeepsTheWaitOfRowsItDidNotReach`). 조회 중 flush가 이미 돈 요청은 refresh 뒤에 다시 돌지 않는다. 그래서 앱 안에 머물러 foreground·네트워크·공유·당겨서 새로고침 같은 계기가 없어도 다시 보낸다. 앱을 다시 실행하면 실행 refresh가 서버 오류 행은 바로 다시 보내고, 429 대기 중이면 저장된 `retryAfter`로 타이머를 다시 건다. 서버가 계속 실패하면 앱이 열려 있는 동안 최대 15분마다 한 건을 다시 보낸다(재시도 상한, NOT_FOUND와 로컬 원인 UNAVAILABLE의 제외는 실서버 연결 때 본다). 429로 함께 묶인 다른 행은 자기 오류가 없어 "연결되면 보내요"로 보인다(429를 받은 행만 "잠시 후 다시 보내요").
- **오류 표(C3-D8, `SubmissionErrorPolicy`):**

| ErrorKind | 행 | flush |
| --- | --- | --- |
| SERVER·INVALID_RESPONSE·UNAVAILABLE (표에 없는 NOT_FOUND도 같음) | PENDING + 오류 기록 + `retryAfter = now + 30초 × 2^(연속 실패−1)`(최대 15분, 타이머가 다시 보냄) | 이 flush의 두 번째면 중단(3차 리뷰) |
| NETWORK·TIMEOUT | PENDING + 오류 기록 | 중단(Ruling 10, 남은 행은 그대로 PENDING) |
| RATE_LIMITED | PENDING + `retryAfter = now + (retryAfterSeconds ?: 60)초` | 중단(Ruling 10). 그때까지 그 계정의 어떤 행도 보내지 않고, 끝나면 타이머가 다시 보냄 |
| SESSION_CHANGED | binding 유지(store 쓰기가 거절되어 SUBMITTING으로 남음) | 중단 |
| UNAUTHENTICATED | PENDING | 중단 |
| VALIDATION·CONFLICT | FAILED(자동 재전송 없음) | 계속 |

`accept`가 `VALIDATION/SUBMISSION_ITEM_MISMATCH`를 돌려주면(서버가 다른 key의 항목을 돌려준 비정상 응답) 그 행도 FAILED가 된다. 이때는 서버에 항목이 이미 있을 수 있는데 줄은 "보낼 수 없는 링크예요"로 남는다. 실서버 연결 때 다시 본다(아래 알려진 한계).

- **실패 격리:** 조정기 안의 모든 단계는 typed 결과다. ITEM-01/03·store·`beforeRefresh`가 예외를 던지면(조정기 coroutine이 아직 active인데 새어 나온 `CancellationException` 포함, 실제 취소는 전파) `UNAVAILABLE/SUBMISSION_STEP_FAILURE`(전송이면 그 행에 PENDING으로 기록) 또는 생략으로 바꾸고 consumer는 계속 산다. runtime scope로 예외가 새지 않아 `bootstrapFailure`도 바뀌지 않는다.
- **view:** ready 전에는 게시하지 않는다(값이 null이라 홈은 Loading. DEBUG 복원이 ready 전에 계정을 바꿔도 빈 "할 일 0개"가 보이지 않는다, `noViewBeforeReadyEvenWhenTheAccountIsRestoredFirst`). session·ready 변경과 각 쓰기 뒤에 `pending()`(로그인: 이 계정+미귀속, 로그아웃: 미귀속만)과 `processingItems(snapshot)`으로 다시 계산한다. **정렬은 이 view 한 곳에서만 한다:** `local`은 SQL의 `(shared_at_us, client_submission_id)` 순서를 그대로 쓰고(`prepareFlush`도 이 순서에 기댄다), `processing`은 게시 때 `(savedAt, id)`로 한 번 정렬한다(C4: 줄에 보이는 저장 시점 `clientCreatedAt ?: createdAt`과 같은 키)(`selectProcessingItems`에는 `ORDER BY`가 없다. ISO text 정렬은 소수 초에서 틀린다). HomePresenter는 순서를 바꾸지 않는다. **한 시점 읽기:** `accept`는 큐 행 삭제와 캐시 쓰기를 한 commit으로 하고, 게시는 `pending()`과 `processingItems()`를 따로 읽는다. 그래서 `accept`도 `viewLock` 안에서 해 두 읽기 사이에 끼지 않게 한다. 한 view에 같은 공유가 '보내는 중'과 '분류 중'으로 함께 나오지 않는다(`viewNeverShowsARowBothQueuedAndProcessing`). **게시 합치기:** 전송 중간의 갱신(행 SUBMITTING 표시, `prepareFlush` 직후, session·ready 변경)은 conflated channel에 요청만 남기고, publisher coroutine 하나가 게시 뒤 200ms를 쉬며 그동안 들어온 요청을 한 번의 재실행으로 합친다(3차 리뷰). flush 끝·refresh 끝·공유 수신·inbox import는 직접 게시하므로 `refresh`가 돌아올 때 view는 최종 상태다. 즉시 응답하는 fake로 100행을 보내면 view 계산이 이전 200회 이상에서 3회로 준다(`flushOfManyRowsCoalescesViewPublishes`). 전송이 느린 실제 네트워크에서도 중간 재계산은 초당 5회 이하다(행당 50ms 전송 100행에서 30회 이하, `slowSendsRecomputeTheViewABoundedNumberOfTimes`). refresh 안의 flush는 직접 게시하지 않고 요청만 남겨 refresh 끝의 게시 한 번이 최종이다. iOS inbox 가져오기는 ready를 제한 없이 기다린다. bootstrap은 실패해도 ready를 게시하므로 영원히 기다리지 않는다. 게시는 `session.withCurrent(snapshot)` 안에서 하므로(lock 순서 viewLock → session gate) 계산 도중 계정이 바뀌면 결과를 버리고 새 계정이 된 뒤 이전 계정 view가 게시되지 않으며, 읽기 실패 때는 같은 계정이면 이전 목록을 유지하고 다른 계정이면 비운다. 그래서 다른 계정의 미전송은 보이지 않는다.
- **DEBUG 시연 hook(C3 Task 7):** `SharedRuntime.debugControls()`는 DEBUG에서만 `DebugControls`를 돌려주고 RELEASE·close 뒤에는 null이다. `delayNextItem01(ms)`는 `FakeStore.delayNext(ITEM_01, ms)`(다음 ITEM-01 한 번만 session 검사 전에 기다림), `createUnboundPending(N)`은 runtime io dispatcher에서(호출자의 main thread가 아니라) ready를 기다린 뒤 미귀속 PENDING 행 N개(새 key, `https://example.com/debug/pending-<i>`, sharedAt 1분 간격·마지막이 지금)를 저장하고 flush를 요청해 홈 view에 보이게 한다(로그인 상태면 그 flush가 바로 귀속·전송). 앱은 debug 경로(Android launch intent extra, iOS launch argument `wl.fake.delayItem01`·`wl.fake.pendingCount`)에서만 부른다. DEBUG·RELEASE가 같은 Kotlin binary라 class는 release `Shared.h`에도 있으며 KDoc에 DEBUG 전용으로 표시했다. `RuntimeDebugControlsTest`가 RELEASE·close 뒤 null, 순서·미귀속·서로 다른 key/URL, 다음 한 번만 지연을 검증한다. hook은 cold start에서만 확실히 적용된다(iOS는 프로세스 시작 때만, Android는 `MainActivity`가 저장 상태 없이 새로 만들어질 때만 읽는다). 이미 실행 중인 앱에 보내면 무시되므로 Android는 `am start -S`, iOS는 `simctl launch --terminate-running-process`로 먼저 종료하고 띄운다.
- **DEBUG 분석 진행:** `DebugAnalysisDriver`(DEBUG이고 ITEM-03이 FAKE일 때만 `beforeRefresh`로 주입)는 refresh마다 `FakeStore.completeDueAnalyses(now, 5초, outcome)`를 불러 현재 계정의 ACTIVE·PROCESSING이면서 5초 이상 된 항목을 READY(이름 = host, 카테고리 = seed 첫 leaf, seed가 없으면 PARTIAL)로 완료한다. `completeAnalysis`와 같은 규칙을 쓰고 타이머는 없다. C4 Task 10 리뷰: runtime의 `itemDetailPresenter()`도 같은 조건에서 상세 GET 직전에 `advance()`를 부른다(실패·예외는 무시하고 GET은 그대로, 실제 취소는 전파). 상세 진입·당겨서 새로고침만으로 분석 완료가 보인다(D7). 검증 `SharedModulesTest.debug_detail_refresh_advances_the_fake_analysis_before_its_get`.
- **검증:** `SubmissionCoordinatorTest`(실제 SQLite + 대본 ITEM-01 + FakeStore, virtual time), `SubmissionErrorPolicyTest`(`ErrorKind.entries` 전체), `ShareTextParserTest`, `DisplayFormatTest`, `DebugAnalysisDriverTest`, runtime 연결 `RuntimeSubmissionsTest`를 Android host·iOS simulator에서 실행한다.

## 상품 상세 Presenter 기반

> 2026-10-07 Task 9 구현. C4 Task 4(2026-10-10)에서 `refresh()`·`onLoaded`·id 정규화·계정 전환 정책(D3)·새는 취소 처리를 더했다.

- **공개 면:** `Presenter`(수명 계약, `close()`만), `ItemDetailState(item, loading, error)`와 `ItemDetailState.Initial`, `ItemDetailPresenter(repository: GetItemRepository, session: AuthSession, dispatcher: CoroutineDispatcher, onLoaded: () -> Unit = {})`의 `state: StateFlow<ItemDetailState>`·`load(id)`·`retry()`·`refresh()`·`close()`. 앱은 생성자 대신 `SharedRuntime.itemDetailPresenter()`를 쓴다. runtime의 gated Get facade(캐시 decorator 포함)·runtime 단일 session·`RuntimeDispatchers.io`로 만든다. 공개 생성자는 commonTest가 test dispatcher를 주입하는 경로다. UI/navigation 람다는 state에 두지 않는다.
- **의존성:** 상품 조회는 `GetItemRepository` 하나뿐이다. 캐시 읽기·쓰기는 하지 않는다(Task 7 decorator 소유).
- **실행 모델:** intent는 어느 스레드에서 불러도 즉시 반환한다. intent 처리, session 관찰, state 발행은 주입 dispatcher의 단일 lane(`limitedParallelism(1)`)에서 순서대로 실행되고, repository 호출만 주입 dispatcher 자체에서 실행한다. scope는 `SupervisorJob`이고 `state`는 읽기 전용 StateFlow다.
- **조회·재시도:** `load(id)`는 loading=true·error=null로 시작한다. 같은 id의 항목이 보이는 중이면(refresh) 항목을 유지하고, 다른 id면 바로 비운다. 성공은 항목 표시, 일반 오류는 기존 항목을 유지한 채 error, `NOT_FOUND`는 항목 제거 + error다. `retry()`(오류 뒤 다시 시도)와 `refresh()`는 같은 동작으로 마지막 id를 다시 조회하며(보이는 항목 유지) 첫 load 전에는 아무것도 하지 않는다. `load(id)`는 id를 canonical 소문자 UUID로 정규화한다(UUID가 아니면 그대로). 그래서 대문자 id로 열어도 refresh 중 항목이 유지된다. 성공 state를 게시한 뒤 lane에서 `onLoaded`를 부른다. runtime은 여기서 `submissions().requestViewPublish()`로 홈 view 재게시를 요청한다.
- **마지막 요청 승리:** 새 load/retry/refresh는 이전 요청을 취소하고 request ID를 올린다. 취소를 무시하고 늦게 도착한 응답도 request ID가 현재가 아니면 버린다.
- **session:** 계정 변경·같은 계정 재로그인(세대 증가)을 관찰하면 진행 요청을 취소하고 `Initial`로 되돌린다. 마지막 id도 지운다(D3: 이전 계정의 항목을 다시 요청하지 않는다). 그래서 이후 `retry()`·`refresh()`는 아무것도 하지 않고 state는 `Initial`이다. 응답 발행은 요청 시점 snapshot으로 `AuthSession.withCurrent` 안에서 하므로 계정 변경과 직렬화되고, 관찰자가 아직 변경을 처리하지 못한 경합에서도 이전 session의 응답은 게시되지 않는다. 관찰보다 먼저 들어온 load는 처리 시작 시 session을 먼저 동기화해 새 계정 요청이 뒤늦은 관찰에 취소되지 않는다.
- **close:** `close()`는 scope를 취소한다. 멱등이며 이후 intent·session 변경·늦은 응답은 대체로 state를 바꾸지 않는다(state는 마지막 값에 멈춘다). 다만 다른 스레드의 in-flight 발행과 close의 순서는 보장하지 않고, close 시점에 진행 중이던 요청의 `loading=true`가 그대로 남는다(현재 테스트가 이를 고정하며 C4에서 다룬다).
- **취소:** 진짜 취소(새 요청으로 교체, session 변경, close)는 전파하고 오류 state로 바꾸지 않는다. 요청 job이 아직 활성인데 repository가 던진 새는 `CancellationException`은 coordinator의 `guarded`처럼 `currentCoroutineContext().ensureActive()`로 구분해 `UNAVAILABLE`/`DETAIL_STEP_FAILURE` 오류로 게시한다.
- **플랫폼 소유자(C4 유지 계약):** Android `ItemDetailPresenterOwner`(`ViewModel`)는 `onCleared()`에서, iOS `ItemDetailPresenterOwner`(`@MainActor @Observable`)는 `close()`/`deinit`에서 Presenter를 닫는다. 두 owner 모두 화면을 그리지 않는다. 자세한 내용은 [Android](android.md)·[iOS](ios.md) 문서의 C2 절에 있다.
- **검증:** commonTest `ItemDetailPresenterTest`(조회·재시도·refresh 오류·NOT_FOUND·마지막 요청 승리·늦은 응답·close·계정/세대 변경과 D3 retry/refresh 무시·관찰 지연 경합·진짜 취소 전파·새는 취소 오류·대문자 id·`onLoaded`·주입 dispatcher)와 `SharedModulesTest`의 runtime Presenter 연결을 Android host와 iOS simulator에서 실행한다. Task 1 interop probe는 삭제했고, Swift Flow 수집·collector 취소·suspend·close·계정 전환은 `SharedInteropTests`가 실제 Presenter·runtime으로, Swift `PlatformTokenSource` callback 성공/오류는 REMOTE ITEM-03 runtime + 도달 불가 base URL로 공개 API만 써서 검증한다(성공은 token이 전달되어 NETWORK, 오류는 `UNAUTHENTICATED`와 Swift `errorCode`).

## 로그인·홈 Presenter (C3)

> 2026-10-07 C3 Task 4. 화면 쪽 소유자는 [Android](android.md)·[iOS](ios.md)의 C3 절.

`SharedRuntime.accountPresenter()`와 `homePresenter()`는 호출마다 새 인스턴스를 만들며(runtime io dispatcher 위), 플랫폼 소유자가 `close()`한다. 둘 다 `ItemDetailPresenter`처럼 단일 레인 scope, 멱등 `close()`, close 뒤 intent 무시를 따르고 생성자는 `internal`이다.

- `AccountPresenter`: `AccountState(restored, account, showFirstRunLogin, signingIn, error)`. 첫 실행 로그인은 복원이 끝난 뒤 저장 플래그를 읽고, 계정 관찰(로그인했으면 플래그 저장)도 복원이 끝난 뒤에 시작한다(복원은 저장 계정을 ready보다 먼저 게시하고 gated facade는 ready 전 쓰기를 버리므로, 그 전에 본 계정은 ready 뒤 현재 값으로 다시 보고 저장한다), 로그인 중 `signIn` 중복 탭은 무시하며, 한 번이라도 로그인했거나 건너뛰면 다시 보이지 않는다(로그아웃 뒤에도).
- `HomePresenter`: `HomeState`(Loading/LoggedOut/LoggedIn)는 `auth.account`와 `SubmissionCoordinator.view`를 결합한다. view가 아직 없거나(ready 전) `accountId`가 현재 계정과 다르면 Loading(또는 로그아웃 상태에서는 빈 목록)이라 계정 전환 중 이전 계정 줄이 나오지 않는다. C7부터 로그인 상태의 줄은 view의 `local`(분석 대기)만이며 view `processing`은 쓰지 않는다. 분류 중·분류 확인·정보 보완은 HOME-01 그룹(`groups`)이고 `todoCount` = 분석 대기 수 + 세 그룹 count다(C7 절). `savedAt`은 state 갱신, 사용자 refresh, 그리고 coordinator `refreshes`가 늘 때마다(foreground처럼 데이터가 같아 view가 같은 refresh, 로그아웃 상태 포함) 새 `clock.now()`와 시각별 `PlatformResources.utcOffsetSeconds`로 다시 계산하고, 화면이 보이는 동안 플랫폼이 1분마다 부르는 `tick()`에도 다시 계산한다(앱을 켜 둔 채 "방금"이 남지 않는다. Android `LaunchedEffect`, iOS `.task`).
- 대기 줄 상태: SUBMITTING → `SENDING`, FAILED → `FAILED`, PENDING은 마지막 오류로 나눈다. 오류 없음·NETWORK·TIMEOUT·SESSION_CHANGED → `WAITING_NETWORK`("연결되면 보내요"), SERVER·INVALID_RESPONSE·UNAVAILABLE·NOT_FOUND·RATE_LIMITED → `RETRYING`("잠시 후 다시 보내요", 타이머가 다시 보냄), UNAUTHENTICATED → `NEEDS_SIGN_IN`("다시 로그인하면 보내요"). 2026-10-09 사용자 확정.
- foreground refresh는 앱 전역 신호가 `submissions().refresh()`를 부르는 구조를 유지한다. C7부터 HomePresenter에도 `appeared()`(홈이 보일 때 HOME-01 조회)와 `foreground()`(coordinator refresh 후 HOME-01)가 있다. 홈이 보이는 중 foreground에서는 두 경로가 함께 돌 수 있고 coordinator single-flight로 합쳐진다(C7 Ruling 4). `refresh()`·`suspend refreshNow()`는 coordinator refresh 뒤 HOME-01까지 끝나야 `refreshing`을 내리고 돌아온다(이미 실행 중이거나 close 뒤면 바로 돌아옴, 호출자 취소는 기다림만 끝낸다). iOS `.refreshable`이 `refreshNow()`를 기다린다.

## 로컬 대기 상세 Presenter (C4)

> 2026-10-10 C4 Task 6. 화면은 묶음 3에서 붙인다.

`SharedRuntime.localSubmissionDetailPresenter()`는 호출마다 새 `LocalSubmissionDetailPresenter`를 만든다. 입력은 coordinator `view`, gated `LocalStore.cachedItemBySubmission`(받아들여진 링크 조회), `SubmissionCoordinator.deleteLocal`, runtime `session`·clock·`utcOffsetSeconds`이고, 단일 레인·멱등 `close()`·close 뒤 intent 무시는 다른 Presenter와 같다. `LocalDetailState(row, canDelete, deleting, deleteFailed, outcome)`이며 view·`load`·`tick`·삭제 종료마다 현재 view를 다시 판정한다.

- **행이 있으면**(key는 정규 UUID로 비교) `row`(host·원문 URL·상대 시각·상태)를 갱신한다. 로그인 view는 홈과 같은 `LocalSubmission.rowStatus()`(HomePresenter.kt의 internal top-level 함수로 옮겨 공유), 비로그인 view는 `LOCAL_ONLY`다. `canDelete`는 SUBMITTING만 false다. ready 전(view null)은 row도 outcome도 없다.
- **행이 없고 outcome이 없으면:** 한 계정의 view 다음에 다른 계정(로그아웃 포함) view가 오면 그 뒤로 이 화면은 아무것도 판정하지 않는다(셸이 계정 전환에 닫는다). 이 표시는 유지된다. 그래서 A → 로그아웃 → B를 지나도 B 이름으로 조회하지 않는다. 비로그인 → A(로그인)는 계정 이탈이 아니다. 로그인 직후 바로 보내져 A의 첫 view에 행이 없어도 조회해서 `MovedTo`가 된다. 비로그인 view면 `Gone`이다. 그 밖에는 view 계정과 같은 session snapshot으로 조회한다(session이 이미 다른 계정이면 다음 view를 기다린다). 항목이 있으면 `MovedTo(itemId)`(PROCESSING·READY 모두), 없으면 `RemovedOnServer`(D19: DELETED로 받아들여져 캐시가 없음), 조회 실패면 `Gone`(삭제 안내 없이 닫힘)이다.
- **삭제:** `delete()`는 `canDelete`이고 진행 중이 아닐 때만 돈다. 진행 중에는 행 없는 view(삭제가 바로 게시한 view)로 판정하지 않고 삭제 결과를 기다린다. 성공이면 `Deleted`, `CONFLICT/SUBMISSION_IN_FLIGHT`(그 사이 전송 시작)면 `deleting`만 내려 곧 올 `MovedTo`를 기다리고, 그 밖의 실패는 `deleteFailed = true`(다음 view에서 false)다.
- outcome은 한 번 정해지면 바뀌지 않는다. `tick()`은 데이터 없이 상대 시각만 다시 계산한다.

## 카테고리·목록 (C5)

> 2026-10-14~15 C5 Task 1~9. 설계 [C5 spec](../../superpowers/specs/2026-10-14-client-c5-category-design.md), 계획 [C5 plan](../../superpowers/plans/2026-10-14-client-c5-category.md).

- **repository(API 단위):** `CategoryRepository`(CAT-01 `catalog(scope, parentId)`, CAT-02 `custom`, CAT-03 `create(command, idempotencyKey)`, CAT-04 `update(id, expectedVersion, patch)`)와 `ItemListRepository.byCategory(categoryId, cursor, limit = 40)`(ITEM-02 카테고리 범위). CAT-01~04는 API마다 binding이 따로라서 runtime이 `RoutedCategoryRepository`로 메서드별 backend를 고른다. `SharedRuntime.categoryRepository()`·`itemListRepository()`가 gated facade다.
- **모델:** `CategoryCatalog`·`CategoryGroup`·`CategoryEntry`(kind 원문 `rawKind` 보존, 모르는 값은 `UNKNOWN`)·`CustomCategoryDetail`·`CategoryCreated`·`CategoryCommand`·`CategoryPatch`(`DescriptionChange.Keep/Set(null 해제)`)·`ItemPage`. custom id는 canonical 소문자 UUID로 바꾼다.
- **mapper:** CAT 응답은 JSON tree를 정확한 wire 타입으로 읽는다(kotlinx Int 디코딩은 `"20"`도 받아서 쓰지 않는다). 카드 `item`은 기존 `mapItem`. PATCH body는 바뀐 필드만, 해제한 설명은 명시적 `null`.
- **오류:** `ClientError.fields`(서버 `details.fields`: `parentId`·`name`·`description`·`examples`·`expectedVersion`)를 더했다. 문자열이 아닌 원소·배열이 아닌 값은 무시한다. 서버 code는 `ClientError.code` 그대로다.
- **입력 규칙:** `CategoryInputRules`가 서버 `UserTextRules`를 옮긴다. 길이는 code point, 설명만 LF·CRLF 허용, Cc 제어문자·짝 없는 surrogate·U+200B/U+FEFF·bidi 제어 금지, 공백 판정은 Unicode 공백 trim/collapse key. 서버는 key에 NFC를 먼저 적용하지만 common Kotlin에 NFC가 없어 Fake만 근사한다(한계 표). 상수 이름은 `NAME_LIMIT` 등이다: `NAME_MAX`는 POSIX `<limits.h>` 매크로라 ObjC 헤더를 깨뜨렸다.
- **Fake:** `FakeTaxonomy`가 서버 `V11__category_management.sql`의 11개 상위·87개 공용 leaf를 옮긴다. 생성 검사 순서는 서버 `CategoryService.create`와 같다(상위·입력 → receipt replay → 60초 5건 → 20개 → 이름 중복). 편집은 found → version → 변경 있음 → 입력 → 같은 내용(version 유지) → 중복. 상품 GET·목록은 현재 custom 행에서 이름을 읽어 rename이 바로 보인다. ITEM-02는 `createdAt DESC, id DESC` keyset cursor. `BoardSeeds`는 칩 숫자만큼(69개) 상품을 만들어 BROWSE count가 보드와 같다. DEBUG hook: `seedLongCategory`(120개, 긴·느린 사진), `delayNextCategoryCreate`, `editCategoryElsewhere`.
- **Remote:** `RemoteCategoryRepository`·`RemoteItemListRepository`가 C2 transport의 session 검사(보내기 전·기다리는 중·돌려주기 전)를 그대로 쓴다. MockEngine 계약은 Fake store를 HTTP로 감싼 `ScriptedCategoryServer`에서 Fake와 같은 시나리오로 돈다(서버 구현 검증이 아니다).
- **캐시:** `CachedItemListRepository`가 ITEM-02 카드를 `LocalStore.upsertItems`(한 transaction, GET 규칙 `version >=`)로 상세 캐시에 쓴다. 쓰기 실패는 페이지를 실패로 만들지 않는다. 페이지(window) 자체는 저장하지 않는다(C7).
- **Presenter 넷:** 공통 기반 `SessionLane`(단일 lane, 요청 시점 snapshot의 `withCurrent` 안에서만 발행, 취소된 job은 발행 안 함, 새는 취소는 `UNAVAILABLE/CATEGORY_STEP_FAILURE`).
  - `CategoryHomePresenter`: BROWSE, 계정별 마지막 상위(`app_state`), 로그인 전은 요청 없음(D5), 빈 groups(D6), `refreshNow()`.
  - `CategoryListPresenter`: hint로 머리를 바로 그림, 머리(공용 CAT-01 BROWSE parent / custom CAT-02)와 ITEM-02가 따로 성공·실패, 개수는 CAT itemCount 우선, `loadMore` 중복 무시·실패 줄, `refresh`(이어 붙인 페이지 버림), `refreshHeader`·`applyEdited`(목록·cursor 유지), `CATEGORY_NOT_FOUND`는 `gone`.
  - `CategoryFormPresenter`: 생성은 SELECT로 상위 11개·사용 개수, 편집은 CAT-02 baseline. 제출은 한 번에 하나, key와 보낸 payload를 함께 보관해 같은 payload면 같은 key(결과를 모르는 실패 뒤에만 유지, 확실한 거절은 지움). 409는 최신 상세 재조회 → 보낸 PATCH의 기대 결과와 같으면 `Saved`, 아니면 폼 교체 + `CONFLICT_LOADED`, 재조회 실패는 `CONFLICT_UNRESOLVED`(저장 꺼짐). 422 `fields`는 칸 오류로.
  - `CategoryPickerPresenter`: SELECT, 선택 칩의 상위를 엶, 시트 안 생성 뒤 그 카테고리를 `result`로(SELECT 재조회 실패해도 detail로).

## C2 최종 검증 요약

> 2026-10-07 Task 10. 명령·건수·로그 경로는 [C2 최종 검증 기록](../../history/architecture/client/c2-final-verification-2026-10-07.md)에 있다.

- 의존성 baseline(Kotlin 2.3.21·AGP 9.0.0·Gradle 9.3.0·catalog)은 Task 1 이후 변경이 없다([호환성 기록](../../history/architecture/client/c2-dependency-compatibility-2026-10-07.md)).
- shared commonTest는 Android host 246개·iOS simulator 243개(차이 3개는 Android host 전용 `OkHttpRedirectTest`), Android 단위 테스트는 debug/release 각 66개, iOS XCTest 81개를 실행했고 실패·오류·skip은 0이다.
- Android Context SQLite driver는 compile/assemble만 확인했고 기기 runtime smoke는 C3로 넘겼다(C3 Task 5에서 확인). Darwin redirect는 Ktor 3.4.3 delegate 소스 검토만 했고 실제 검증은 C12다. 실서버 호출은 어디에서도 실행하지 않았다.

## C3 최종 검증 요약

> 2026-10-07 C3 Task 8. 명령·건수·로그 경로는 [C3 검증 기록](../../history/architecture/client/c3-verification-2026-10-07.md#최종-로컬-검증-task-8)에 있다.

- 의존성 추가 없음. shared commonTest는 Android host 364개·iOS simulator 361개(C3 시작 246·243), Android 단위 테스트 debug/release 각 87개(66), iOS XCTest 116개(81)이고 실패·오류·skip 0이다. `gen_tokens` 테스트·`--check`, Android assemble·lint(오류 0), `linkReleaseFrameworkIosArm64`, iOS Release simulator build가 통과했다.
- Review Focus 1~5는 commonTest(`SubmissionCoordinatorTest`·`LocalStoreContractTest`·`SchemaMigrationTest`·`ShareTextParserTest`)와 XCTest(`InboxWriterReaderTests`·`ShareTextExtractorTests`)로 고정했다. 계정 전환·강제 종료 복구는 두 앱에서 debug hook으로 직접 확인했다.
- 실서버·실제 인증·실기기 공유 확장은 실행하지 않았다("인증 연결" 단계).
- PR #12 리뷰 반영(2026-10-09) 뒤 shared commonTest Android host 378개·iOS simulator 375개, Android 단위 테스트 각 91개, iOS XCTest 117개다([리뷰 반영 기록](../../history/architecture/client/c3-pr12-review-2026-10-09.md)).

## 알려진 한계와 인계 단계

> C2 최종 리뷰와 C3 각 task 리뷰에서 수정하지 않고 남긴 경미한 결함이다. "상태"가 비어 있는 행은 **수정되지 않았다.** 해당 단계가 시작될 때 먼저 처리한다. 후속 단계 표는 [C2 계획의 후속 단계 인계](../../superpowers/plans/2026-10-07-client-c2-kmp-core.md#후속-단계-인계)와 [C3 계획의 후속 단계 인계](../../superpowers/plans/2026-10-07-client-c3-share-save.md#후속-단계-인계초안)에 있다. 플랫폼 화면 쪽 한계는 [Android](android.md#c3-남은-점)·[iOS](ios.md#c3-남은-점) 문서에 있다.

### C2에서 넘어온 항목

| 한계 | 담당 단계 | 상태 |
|--|--|--|
| `pending()`이 ISO 텍스트로 정렬되어 같은 초 안에서 순서가 틀린다 | C3 | 해결(`fff233a`): v2 `shared_at_us` 정수 정렬 |
| `accept`가 `item.clientSubmissionId == submissionId`를 확인하지 않는다 | C3 | 해결(`fff233a`): `Uuid.parse` 비교, 다르면 `SUBMISSION_ITEM_MISMATCH` |
| `saveSubmission`이 기존 key를 다른 URL로 다시 저장하면 조용히 덮어쓴다 | C3 | 해결(`fff233a`): 같은 key·다른 URL은 `CONFLICT/SUBMISSION_KEY_REUSED` |
| 첫 facade 호출이 호출 스레드에서 SQLite driver를 연다. RELEASE도 `getItemRepository`용 DB를 연다 | C3 | 해결(`fff233a`, 첫 open 취소 `108a07f`): `LazyDriver`가 첫 실제 사용 때 io에서 한 번만 연다 |
| DEBUG seed가 실패하면 runtime이 조용히 ready가 되지 않는다 | C3 | 해결(`fff233a`, handler 범위 `108a07f`): ready 게시 + `bootstrapFailure` |
| `changeAccount`가 공개 `MutableAuthSession`을 통해 Swift에서 보인다 | C3 | 해결(`c791412`): `MutableAuthSession` internal, 앱은 `auth()`만 쓴다 |
| Swift 테스트가 호스트 앱의 실제 `wishlist.db`를 공유한다 | 테스트 격리 후속 | 일부(`5846212`): XCTest host에서 앱 신호(inbox·refresh·네트워크)는 끈다. host 앱은 여전히 runtime을 만들고 debug 복원·seed를 같은 DB에 실행하며 여러 테스트 runtime도 그 파일을 연다. 테스트 전용 DB 경로가 필요하다 |
| Fake는 UUID를 소문자로 정규화하지만 cache·LocalStore는 호출자의 원본 ID를 쓴다(대문자 ID는 stale cache row를 남기고, Presenter는 refresh 때 표시 중인 item을 버린다) | C4 | 해결(`da68a51` cache·LocalStore 정규화, `84c60bb` Presenter id 정규화) |
| 계정이 바뀐 뒤 `retry()`가 이전 계정의 마지막 ID를 다시 요청한다(서버가 owner 범위라 누출은 없음) | C4 정책 결정 | 결정 D3(`84c60bb`): session 변경 때 마지막 ID를 버려 `retry()`·`refresh()`가 아무것도 하지 않는다 |
| repository의 의도치 않은 `CancellationException`이 `loading=true`를 남긴다. `close()` 뒤 state는 마지막 값을 유지한다 | C4 | 해결(`84c60bb`): 새는 취소는 `DETAIL_STEP_FAILURE` 오류로 게시. close 뒤 state가 마지막 값에 멈추는 것은 의도 |
| 해독할 수 없는 cache row 하나가 그 item의 네트워크 GET을 막는다(계획대로의 동작) | C4에서 cache miss 처리 검토 | 해결(`da68a51`): 해독 불가 행은 같은 transaction에서 지우고 없는 것으로 읽어 네트워크 GET으로 채운다(`processingItems`도 같은 규칙) |
| `ScriptedItemServer`가 UUID가 아닌 id에 404를 돌려주지만 서버·Fake는 400이다 | fixture를 다시 만질 때(C4) | 해결(2026-10-09 연동 보완): 정규 36자 UUID 검사·400 오류, 생성 입력·시각 계약과 공통 시나리오 보강 |
| Swift enum 이름 `.theRelease`가 어색하고, `RemoteConfig`는 https·path prefix를 검사하지 않는다 | 다듬기(C4/C12) | C12로 이월(D18) |

### C3에서 생긴 항목

| 한계 | 담당 단계 |
|--|--|
| ITEM-01 `NOT_FOUND`는 표에 없어 PENDING + 오류 기록으로 둔다(Ruling 9). 항상 404인 endpoint면 계속 재전송한다 | 인증 연결(실서버 ITEM-01 검증) |
| `accept`의 `SUBMISSION_ITEM_MISMATCH`가 행을 FAILED로 두지만 서버에는 항목이 있을 수 있다 | 인증 연결(실서버 ITEM-01 검증) |
| `close()`는 진행 중인 HTTP 요청을 기다리지 않는다(HttpClient·engine도 같은 정리에서 닫힘). 정리가 마지막 store 호출의 `finally`에서 돌아 `koinApplication.close()` 예외가 그 호출로 새어 나올 수 있다 | 인증 연결(REMOTE 활성화 전 정리 best-effort화) |
| signIn이 seed 중 취소되면 저장 계정·session은 새 계정인데 `account`는 null로 남는다(취소에서만). 계정 전환 때 두 계정 사이에 잠깐 로그아웃 상태가 게시된다(화면 깜빡임 가능, 화면은 `Loading`으로 가림) | 인증 연결(Firebase facade로 교체할 때) |
| 첫 실행 플래그 읽기 실패는 "안 봄", 쓰기 실패는 버린다. signIn의 seed 실패는 기록 없이 무시한다(logger 없음) | 인증 연결 |
| NETWORK·TIMEOUT·RATE_LIMITED, 그리고 한 flush의 두 번째 서버 쪽 오류에서 flush를 멈춰 실패 행이 다음 신호·타이머까지 나머지를 늦춘다(Ruling 10·3차 리뷰, 의도. 서버 쪽 오류 행 하나만으로는 멈추지 않는다). 행마다 view를 다시 계산하던 비용은 PR #12 리뷰의 게시 합치기와 200ms 게시 간격으로 제한했다 | C7(목록 규모가 커질 때) → C7에서 다루지 않음, 남김(목록 API·병렬 조회는 실서버 연결 때) |
| 테스트 보강: 닫힌 store 호출 테스트가 close 뒤 DB 미접촉을 단언하지 않는다(`homePresenter()`/`accountPresenter()` runtime 연결 테스트는 PR #12 리뷰에서 추가) | 다음 Presenter 변경 때(C4) → 해결(`932281e`): `RuntimeCloseLeaseTest`가 close 뒤 graph store 호출의 DB 미접촉을 단언 |
| 계층: `data.fake.FakeAuthFacade`가 `di.BOOTSTRAP_FAILURE`를, `data.local.SqlLocalStore`가 `di.RUNTIME_NOT_READY`를 가져온다. release `Shared.h`에 DEBUG 전용 `DebugControls`가 남는다(같은 Kotlin binary) | 다듬기(C12) |
| DEBUG Fake 전용: `failNext`/`delayNext`가 `SESSION_CHANGED` 거절 전에 소비되고, DEBUG 분석 진행이 대기 중인 `failNext(CAT_01)`를 소비할 수 있다 | debug 도구를 다시 만질 때 |

참고: `ItemDetailPresenter`의 `CoroutineDispatcher` 생성자는 Android 단위 테스트가 쓰므로 Kotlin에서는 공개로 두며(`@HiddenFromObjC`는 생성자에 적용할 수 없다), Swift는 `SharedRuntime.itemDetailPresenter()`만 쓴다. C3의 `AccountPresenter`·`HomePresenter` 생성자는 `internal`이다(Android 소유자 테스트는 그래서 reflection을 쓴다). `data.fake` 계층과 `RuntimeDispatchers`는 `internal`이라 RELEASE `Shared.h`에 나오지 않는다.

### C4에서 생긴 항목

| 한계 | 담당 단계 |
|--|--|
| 같은 version의 표시 metadata(목적 이름·색·아이콘)는 그 항목의 GET에서만 갱신된다. `accept`(전송 응답)나 목록 경로는 같은 version의 cache 행을 덮지 않으므로 목록·목적 화면은 갱신 시점이 다를 수 있다 | C5: 카테고리 목록 카드도 GET 규칙으로 캐시에 써서 목록을 본 상품은 풀림. 목적 화면은 C6 |
| 같은 항목에 겹친 GET이 있으면 version이 같은 채 먼저 시작한 응답이 나중에 써서 표시 이름이 되돌아갈 수 있다(마지막 쓰기 승리) | C5에서도 남김(목록 응답도 같은 규칙, C5 한계 표). C7: window·HOME 카드도 같은 GET 규칙이라 남김 |
| `LocalSubmissionDetailPresenter`는 계정을 떠난 뒤 다음 load 전까지 아무것도 판정하지 않는다(sticky skip, Ruling 5). 셸이 늦게 닫으면 그 사이 화면은 미결정 상태다 | 다듬기 |
| 웹뷰 실기기 확인(D16 외부 앱 확인창 빈도, `window.opener` 손실): 2026-10-10 미확인, [PR B 기록](../../history/architecture/client/c4-pr-b-implementation-2026-10-10.md#실기기-확인-항목미확인) | PR B·인증 연결 |

### C5에서 생긴 항목

| 한계 | 담당 단계 |
|--|--|
| Fake 이름 중복 비교에 NFC가 없다(서버는 NFC 뒤 비교). NFD로 쓴 같은 한글 이름이 Fake에서는 중복이 아니다 | Remote 전환 때 실서버로 확인 |
| 목록 `refresh()`는 이어 붙인 페이지를 버리고 첫 페이지부터 받는다. 목록은 foreground 갱신을 하지 않는다 | C7(anchor 갱신) → 해결(`536f697`·`46b73a7`·`9a01001`): 첫 보이는 카드 anchor window 교체·foreground 갱신·`loadNewer` |
| 카테고리 편집은 item version을 올리지 않아, 편집 전에 시작한 목록·GET 응답이 늦게 오면 같은 version으로 옛 이름을 캐시에 덮을 수 있다(C4 한계 2와 같은 마지막 쓰기 승리). 화면은 `applyEdited`로 바로 고친다 | C7 window 캐시 → C7에서도 남김(window 카드도 같은 규칙) |
| 생성 응답을 잃은 뒤 입력을 바꿔 다시 만들면 새 key라서 처음 시도가 실제로 성공했다면 카테고리가 하나 더 생길 수 있다(이름이 같으면 중복 409로 막힘). 폼을 닫았다 다시 열어도 보낸 payload는 잊는다 | 알려진 한계 |
| code point 상한 근처의 emoji 묶음은 반쪽 대신 통째로 빠진다 | 알려진 한계 |
| skeleton 제한 시간 3초. 그 뒤 온 사진은 1:1 칸을 채워 자른다 | 알려진 한계 |

## 목적 화면 (C6)

`PurposeRepository`는 PUR-01 SUMMARY 전체 snapshot·PUR-02 생성·PUR-03 상세·PUR-04 변경 필드 PATCH를 제공한다. `PurposeStyleKeys`는 대문자 wire key와 소문자 UI token 경계를 고정한다. 기존 C2 `Purpose`·`CatalogRepository`는 테스트·seed 호환용으로 남고 새 화면은 사용하지 않는다. SELECT는 C8 소비 화면에서 연결한다.

`PurposeHomePresenter`, `PurposeDetailPresenter`, `PurposeFormPresenter`는 `SessionLane`의 단일 실행 lane과 계정 snapshot publication guard를 사용한다. 홈은 기존 목록을 유지하며 갱신 실패를 알린다. 상세 머리와 후보 페이지는 독립 실패·재시도를 제공한다. 머리 GET·편집·충돌 복구 응답은 version과 membershipVersion을 각각 비교해 최신 정보와 최신 후보 구성을 보존한다. C6에서는 첫 페이지 교체·이어 붙이기만 제공했고 anchor 복원은 C7에서 더했다(아래 C7 절).

생성 폼은 응답 유실 가능 실패에만 payload와 멱등 key를 보관한다. 편집은 바뀐 필드만 보내며 빈 설명은 명시 null이다. C5의 충돌 복구 정책(최신값이 요청값이면 성공, 아니면 최신 초안 교체·안내, 재조회 실패 시 초안 유지·저장 차단)을 따른다. 제출 중 입력·닫기를 잠그고 계정 변경과 close는 요청을 취소한다. 오프라인 편집 큐는 없다.

[설계](../../superpowers/specs/2026-10-24-client-c6-purpose-design.md) · [실행·검증 기록](../../history/architecture/client/c6-purpose-implementation-2026-10-24.md).

### C6 PR #23 리뷰 후속

목적 편집 폼은 충돌 재조회로 받은 서버 snapshot을 `PurposeFormState.recoveredDetail`에 보관한다. 이 값은 이후 초안 수정에도 유지되고 새 폼·계정 변경에서는 지운다. 플랫폼의 취소·버리기 경로는 입력 초안 대신 이 snapshot을 상세에 적용하므로 편집을 재개할 때 복구 전 version을 다시 사용하지 않는다. 상세 `applyEdited`와 머리 GET은 두 독립 카운터로 snapshot을 합친다. 이름·설명·색·아이콘·updatedAt은 더 높은 `version`, 후보 수·activity·allowedActions는 더 높은 `membershipVersion`의 값을 사용한다. 목적 편집은 membershipVersion을, 후보 구성 변경은 version을 올리지 않으므로 두 카운터를 사전식으로 비교하거나 어느 하나가 낮다고 snapshot 전체를 버리지 않는다. 진행 중인 머리 GET은 더 최신 후보 구성을 담을 수 있어 취소하지 않으며, 늦은 응답도 같은 규칙으로 합친다.

## 홈·연속 처리·목록 anchor (C7)

> 2026-10-24 C7 Task 1~5(공유 모듈). [설계](../../superpowers/specs/2026-10-24-client-c7-home-review-flow-design.md) · [계획](../../superpowers/plans/2026-10-24-client-c7-home-review-flow.md) · [구현·검증 기록](../../history/architecture/client/c7-home-review-flow-implementation-2026-10-24.md).

- **ITEM-02 window:** `ItemPage`에 `previousCursor`·`anchorCursors`(카드 id → anchor token)·`anchor: ItemAnchor?(requestedItemId, resolvedItemId, resolved)`를 더했다(기존 생성자 호환 기본값, page 모드는 anchor=null). `ItemListRepository.byCategoryAround`/`byPurposeAround(id, anchor, before=20, after=20)`. Fake는 공용 `fakeWindow`·`validWindowQuery`(FakeWindow.kt)로 ITEM-02·HOME-02를 같은 규칙으로 만든다.
- **HomeRepository:** `summary()`(HOME-01), `group(group, cursor?, limit=20)`·`groupAround(group, anchor, before, after)`(HOME-02). `HomeSummary`는 세 그룹을 enum 순서로 늘 채우고 미리보기마다 HOME-02 anchor token을 가진다. runtime은 API별 backend를 고르는 `RoutedHomeRepository`를 `CachedHomeRepository`로 한 번 감싸고 `SharedRuntime.homeRepository()`가 gated facade다.
- **HomePresenter:** `SessionLane` 기반. `HomeState.LoggedIn(pending, groups, purposes, todoCount, summaryLoaded, summaryError, refreshing, refreshFailed)`. `groups`는 count>0만, 보드 순서(분류·목적 확인 → 정보 보완 → 분류 중)다(Ruling 1). 요약은 받은 계정과 함께 보관해 다른 계정 화면에 게시하지 않는다. HOME-01은 `appeared()` 뒤에만 조회하며 coordinator `refreshes` 증가에도 다시 읽는다(single-flight, 진행 중 요청이 있으면 한 번 더 예약). 실패는 보이는 요약을 유지하고 `refreshFailed`, 첫 조회 실패는 `summaryError`다. timer 조회는 없다.
- **HomeFlowPresenter:** `SharedRuntime.homeFlowPresenter()`. 분류·목적 확인과 정보 보완만 시작한다. `start(group, startAnchor?)`는 첫 페이지 또는 미리보기 anchor window, `pass()`는 서버 저장 없는 임시 넘김, `restart()`는 세션 넘김 기록만 지우고 첫 페이지를 다시 읽는다. `foreground()`는 현재 큐의 첫 anchor로 window를 다시 읽고 이미 넘긴 id를 빼며, 현재 카드가 사라지면(`anchorResolved=false`) 대체 카드부터 이어 간다. 남은 카드가 2장 이하면 다음 page를 미리 읽는다. `position`/`total`은 Presenter가 계산한다(`total = 넘김 + 남은 수`). 시작 실패는 ERROR+retry, foreground·이어 읽기 실패는 큐를 조용히 유지한다(큐가 비었을 때의 이어 읽기 실패만 ERROR).
- **목록 anchor:** `ItemWindow`(내부, 불변)가 items·양쪽 cursor·카드 anchor를 보관한다. `CategoryListPresenter`·`PurposeDetailPresenter`의 `refresh(anchorItemId?)`·`foreground(anchorItemId?)`는 아는 anchor면 window로, 아니면 첫 페이지로 전체를 교체하고 `AnchorRestore(resolvedItemId, sameItem, token)`을 게시한다. 플랫폼은 token마다 한 번 적용한다. `loadNewer()`는 `previousCursor`로 앞에 붙인다. foreground는 다른 요청 진행 중이면 무시하고, 머리·목록 실패를 조용히 처리한다.
- **남은 점:** `AnchorRestore` 계산이 두 Presenter에 중복되어 있다. `loadNewer` 실패 표시(`prependFailed`)는 없고 플랫폼이 위쪽 끝을 떠났다가 돌아올 때 다시 부른다(Ruling 9). 조용한 ITEM-02 window foreground 실패·`loadNewer` 실패 경로는 Presenter 단위 테스트가 없다(기록의 예외 확인 절).

## 상품 변경·사진 (C8)

> 2026-10-27 C8 Task 1~4(공유 모듈). [설계](../../superpowers/specs/2026-10-27-client-c8-item-mutations-design.md) · [계획](../../superpowers/plans/2026-10-27-client-c8-item-mutations.md) · [구현·검증 기록](../../history/architecture/client/c8-item-mutations-implementation-2026-10-27.md).

- **명령과 저장소:** `Change<T>`(`Keep`/`Set`/`Clear`)로 생략·값·null을 구분하는 `ItemEdit`·`ManualCompletion`·`ReviewCommand`. `ItemMutationRepository`(ITEM-04~08)와 Kotlin-internal `SnapshotItemMutationRepository`(요청 시점 `SessionSnapshot`). Remote는 `AuthenticatedTransport.callFor(session, snapshot, …)`로 보내기 전 snapshot을 비교한다. facade 체인은 Gated → `CachedItemMutationRepository` → Routed다.
- **ItemChanges:** 캐시 decorator가 성공 결과를 upsert(삭제는 제거)한 뒤 `ItemChange.Updated/Deleted`를 발행한다(replay 없음·버퍼 64·오래된 것 버림). 카테고리 목록·목적 상세는 `ItemWindow.patch/remove`로 카드를 교체·제거·삽입하고, 목적 머리·목적 탭·홈은 `ChangeReread`로 알림 묶음당 한 번만 다시 읽는다. polling은 없다.
- **ItemDraft:** `ItemDraftRules`가 dirty·텍스트 검사(바뀐 값만, 1~200 code point)·명령 선택(`MANUAL_COMPLETE` 허용 + 정보 보완이면 ITEM-07)·409 rebase를 맡는다. 사진은 `PhotoDraft`(`Keep`/`Removed`/`Picked`). 공용 `DraftPhotoUploads`·`DraftCommands`를 상세·연속 처리 Presenter가 함께 쓴다.
- **멱등·409:** ITEM-06은 사용자 동작마다 새 UUID key, NETWORK·TIMEOUT·SERVER 뒤 같은 동작의 재시도는 같은 key다. 단, key는 발급할 때의 item version에 묶인다. 그 사이 항목 version이 바뀌면(앞선 요청이 서버에서 실행됐을 수 있음) 다음 탭은 새 key를 쓴다. 상세와 연속 처리 보완 카드가 같은 규칙이다. 편집·보완·검토의 VERSION/STATE 409는 ITEM-03 재조회 후 rebase(편집·보완) 또는 최신 카드 복귀·조용한 제거(검토)다.
- **사진:** `JpegPhoto.prepare`(메타데이터 제거·SOF 검사·5 MiB·긴 변 ≤ 2048), `MediaRepository`(MEDIA-01/02)·`MediaObjectStore`(signed PUT, 인증 헤더 없음, 별도 client), `PhotoUploader`(재시도 규칙, PUT 412 = 업로드됨, `MEDIA_BUSY` 대기 1~10초, 매 PUT 전 세션 확인). 규칙은 [QA-CLI-021](../../learning/client/q-and-a/QA-CLI-021-signed-put-412-is-uploaded.md). `PhotoBytes`가 플랫폼 JPEG byte를 넘긴다(iOS는 `photoBytes(data:)`).
- **모델·localdb:** `ProductSnapshot.imageMediaId`·`imageKey`, `WishlistItem.deletionImpact`, `PurposeOption`(PUR-01 SELECT), `ClientError.reason`. localdb v4가 `item_cache.product_image_media_id`를 더했다.
- **Presenter:** `ItemDetailPresenter` 확장(편집 초안·저장·삭제 확인·재분석·사진·`discardPrompt`), 신규 `PurposePickerPresenter`, `HomeFlowPresenter` 확장(`confirm`/`defer`는 카드를 먼저 빼고 ITEM-08을 runtime scope에서 보냄, 실패는 맨 앞 복귀, fill `saveFill`/`reanalyze`, 요약 `확정 n · 보류 n`·`저장 n · 건너뜀 n`).
- **runtime·DEBUG:** DEBUG에서 ITEM-04~08·MEDIA-01/02·PUR-01 SELECT는 FAKE, RELEASE는 UNAVAILABLE. Remote는 MockEngine 테스트로만 조립·검증했고 실서버 검증은 아니다. DEBUG hook은 `editItemElsewhere`·`failNextItemMutation`(MEDIA 포함)·`makeReanalyzable`·`delayNextReviewDecision`·`fakeMediaBytes`다.
- **남은 점:** 진행 중 페이지 읽기가 변경 전 카드 값을 되돌릴 수 있다(다음 refresh에서 회복). 런타임 종료로 취소된 결정은 `UNAVAILABLE`이 된다. `ItemEdit`의 `require`는 Swift에서 보인다. 미리보기 썸네일은 `imageMediaId` 없이 URL로 key한다. 전체 목록은 [C8 기록](../../history/architecture/client/c8-item-mutations-implementation-2026-10-27.md#알려진-한계와-미룬-minor).
