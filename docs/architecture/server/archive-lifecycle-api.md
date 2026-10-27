# B10 아카이브 생명주기 API

> 2026-10-27 · 정책 확정 · ARC-01~09(V24) · [제품 정책](../../history/product-planning/mvp/decisions/b10-archive-lifecycle-policy-2026-10-27.md) · [설계](../../superpowers/specs/2026-10-27-b10-archive-lifecycle-design.md) · [구현 이력](../../history/architecture/server/b10-archive-lifecycle-implementation-2026-10-27.md)

모든 route는 Firebase 인증 owner 범위다. 다른 owner의 자원은 없는 자원과 같은 404이며, 오류 envelope·ID/key 형식(canonical UUID)·`Idempotency-Replayed` header는 기존 API와 같다. 응답의 이미지 URL은 기존 규칙대로 사용자 사진(READY media)이면 1시간 signed URL, 아니면 외부 URL이며 `imageMediaId`를 함께 준다.

## 상태 모델

| 시점 | 목적 | 후보 상품 | 기록 |
| --- | --- | --- | --- |
| 아카이브(ARC-02) | ACTIVE → ARCHIVED, version +1 | ACTIVE → ARCHIVED, version +1. PROCESSING은 진행 중 job 취소 후 FAILED_RETRYABLE(`ANALYSIS_RETRYABLE_FAILURE`) | 생성(version 1) + 후보 snapshot |
| 제목 수정(ARC-06) | 변화 없음 | 변화 없음 | title·version +1 |
| 복원(ARC-08) | ARCHIVED → ACTIVE, version +1, 활동 시각 유지 | ARCHIVED → ACTIVE, version +1. 삭제된 custom category 참조는 CUSTOM_CATEGORY_DELETED로 전환. 중복 쌍 재계산 | 제거(snapshot 포함) |
| 기록 삭제(ARC-09) | ARCHIVED → DELETED, version +1 | ARCHIVED → DELETED tombstone, 사진 해제 | 제거(snapshot 포함) |

아카이브 중인 상품과 목적은 어떤 사용자 명령으로도 바뀌지 않는다(상품 allowedActions 빈 목록, 목적은 ACTIVE 조회에서 404). Worker 결과도 ACTIVE·PROCESSING이 아니면 반영되지 않으므로 기록 snapshot과 원본 상품은 기록이 사라질 때까지 함께 고정된다. 목적의 membershipVersion은 연결이 바뀌지 않으므로 아카이브·복원에서 변하지 않는다.

기록은 목적당 하나만 존재한다. 복원·삭제는 기록 row를 지우며, 다시 아카이브하면 새 기록 ID가 생긴다.

## ARC-01 종료 확인

`GET /v1/purposes/{id}/archive-preview?purchasedItemId=&limit=&cursor=`

- 대상은 owner의 ACTIVE 목적(없으면 404 `PURPOSE_NOT_FOUND`). 후보는 목적에 연결된 ACTIVE 상품 **전체**이며 분석 상태·이름 유무로 거르지 않는다.
- `limit` 기본 20·최대 100, `cursor`. `purchasedItemId`는 선택이며 현재 후보가 아니면(다른 owner·다른 목적·ARCHIVED/DELETED 포함) 409 `ARCHIVE_PURCHASE_NOT_CANDIDATE`다. 알 수 없는/중복 query·형식 오류는 400 `INVALID_ARCHIVE_QUERY`, 해석할 수 없거나 다른 owner·목적·구매 선택의 cursor는 400 `INVALID_ARCHIVE_CURSOR`.
- 200:

```json
{
  "purpose": {"id":"…","name":"캠핑","description":null,"colorKey":"MINT","iconKey":"TENT","version":3,"membershipVersion":7},
  "candidateCount": 4,
  "candidateLimit": 500,
  "analysisInProgressCount": 1,
  "archivable": true,
  "blockingReason": null,
  "purchasedItem": {"…WishlistItemDto"},
  "items": [{"…WishlistItemDto"}],
  "nextCursor": null,
  "previewToken": "64 hex"
}
```

- `blockingReason`은 `EMPTY_PURPOSE`(후보 0) 또는 `TOO_MANY_CANDIDATES`(500 초과)이며 그때 `archivable=false`, `previewToken=null`이다. `analysisInProgressCount`는 아카이브하면 분석이 멈출 후보 수다.
- `items`는 createdAt DESC·ID DESC 페이지, 다음 페이지는 `(created_at,id) < (?,?)` 배타 경계다. 구매 상품도 목록에 그대로 포함된다. items·count·token은 한 REPEATABLE READ snapshot이다.
- `previewToken`은 owner·목적 ID/version/membershipVersion·구매 선택·**전체 후보의 ID:version**(ID 순)에 대한 SHA-256이다. 읽은 페이지와 limit에 무관하다. cursor는 이 token에 묶이며, 다음 페이지를 읽는 사이 후보가 추가·이동·편집되거나 분석이 끝나면 409 `ARCHIVE_PREVIEW_CONFLICT`로 처음부터 재확인하게 한다.

## ARC-02 아카이브 확정

`POST /v1/purposes/{id}/archives`, UUID `Idempotency-Key` 필수.

```json
{"expectedVersion":3,"previewToken":"…64 hex…","purchasedItemId":null}
```

세 key 모두 필수이며 `purchasedItemId`는 UUID 또는 null이다. 그 외 형식 오류는 422 `INVALID_ARCHIVE_INPUT`(`details.fields`).

처리 순서: **owner 잠금 → receipt 조회(replay) → ACTIVE 목적 → 목적 잠금 → version → 빈 목적 → 500 상한 → 후보 전체 잠금(ID 순) → 구매 후보 → token → 사진·job 잠금 → 쓰기·receipt**. owner 잠금이 목적과 후보 집합을 고정하므로 상한 초과 목적은 상품 행을 잠그기 전에 거절한다.

| 조건 | 응답 |
| --- | --- |
| 목적 없음·다른 owner·이미 ARCHIVED/DELETED | 404 `PURPOSE_NOT_FOUND` |
| expectedVersion 불일치 | 409 `PURPOSE_VERSION_CONFLICT`, `details.currentVersion` |
| 후보 0 | 409 `ARCHIVE_EMPTY_PURPOSE` |
| 후보 500 초과 | 409 `ARCHIVE_CANDIDATE_LIMIT_EXCEEDED` |
| 구매 상품이 현재 후보 아님 | 409 `ARCHIVE_PURCHASE_NOT_CANDIDATE` |
| 전체 후보 상태가 확인 때와 다름 | 409 `ARCHIVE_PREVIEW_CONFLICT` |
| 같은 key·다른 요청 | 409 `IDEMPOTENCY_KEY_REUSED` |

성공 201 + `Location: /v1/archives/{archiveId}`. 같은 key·같은 요청은 저장 당시 결과를 200 + `Idempotency-Replayed: true`로 돌려준다. 이후 복원·삭제가 있었어도 다시 아카이브하지 않는다.

```json
{"archive":{"id":"…","title":"캠핑","version":1,"archivedAt":"…","candidateCount":4,"purchasedItemId":null,
  "purpose":{"id":"…","name":"캠핑","description":null,"colorKey":"MINT","iconKey":"TENT"}},
 "purposeVersion":4}
```

목적+전체 후보의 ARCHIVED 전환, 진행 중 job 취소(execution token·lease 해제), snapshot·기록·receipt는 하나의 transaction이다. 하나라도 실패하면 전부 rollback한다.

## snapshot

후보마다 당시 값을 복사한다: 상품 ID·상품명·브랜드·가격/통화·원본 URL·외부 이미지 URL·사용자 사진 mediaId·카테고리(kind `PUBLIC`/`CUSTOM`·ID·이름·상위 ID)·구매 여부·상품 저장 시각. 목적은 ID·이름·설명·colorKey·iconKey를 복사한다. 이후 목적·카테고리 수정/삭제와 무관하게 기록 조회는 활성 목적·카테고리를 join하지 않는다. 사진은 snapshot이 mediaId로 따로 참조하므로 OPS-01 정리가 지우지 않는다.

순서(`position`)는 구매 상품 0, 나머지는 createdAt DESC·ID DESC다.

## ARC-03 기록 목록

`GET /v1/archives?limit=&cursor=` — limit 기본 20·최대 50. 최근 종료순(archivedAt DESC·ID DESC), 배타 cursor(owner에 묶임). 400 `INVALID_ARCHIVE_QUERY`/`INVALID_ARCHIVE_CURSOR`.

```json
{"archives":[{"id":"…","title":"캠핑","version":1,"archivedAt":"…","candidateCount":4,
  "purpose":{"id":"…","name":"캠핑","description":null,"colorKey":"MINT","iconKey":"TENT"},
  "previews":[{"itemId":"…","imageUrl":"…","imageMediaId":null}],
  "purchasedItem":{"…ArchiveItemDto"}}],
 "totalCount":1,"nextCursor":null}
```

`previews`는 position 순 앞 3개 후보(이미지가 없으면 imageUrl null), `purchasedItem`은 없으면 null이다. PUR-01의 `archiveSummary`는 이 기록 수와 최근 종료 제목 3개다.

## ARC-04 기록 상세

`GET /v1/archives/{id}` — 404 `ARCHIVE_NOT_FOUND`, 형식 오류 400 `INVALID_ARCHIVE_ID`. 목록 항목에서 previews를 뺀 값에 `allowedActions:["EDIT_TITLE","RESTORE","DELETE"]`를 더한다. 삭제 확인의 count는 `candidateCount`, 펼침 목록은 ARC-05를 쓴다.

## ARC-05 기록 후보

`GET /v1/archives/{id}/items?limit=&cursor=` — limit 기본 20·최대 100, position 순, cursor는 owner·기록에 묶인 position. 기록은 바뀌지 않으므로 token이 없다.

`ArchiveItemDto`: `{itemId, position, purchased, productName, brand, price, currency, sourceUrl, imageUrl, imageMediaId, category:{id,kind,name,parentId}|null, savedAt}`. price는 기존 상품 응답과 같은 decimal 문자열 규칙이다.

## ARC-06 제목 수정

`PATCH /v1/archives/{id}` body `{"expectedVersion":1,"title":"작년 캠핑"}`. 두 key만 허용. title은 목적 이름 규칙(공백 제외 1자 이상, 최대 40 code point)이며 위반은 422 `INVALID_ARCHIVE_INPUT`. version 불일치 409 `ARCHIVE_VERSION_CONFLICT`(`currentVersion`), 없으면 404. 같은 제목은 version을 바꾸지 않고 현재 상세를 준다. 원래 목적 snapshot·목적 row·다른 기록은 바뀌지 않는다. 200은 ARC-04와 같다.

## ARC-07 복원 확인

`GET /v1/archives/{id}/restoration-preview`

query parameter를 받지 않으며 있으면 400 `INVALID_ARCHIVE_QUERY`다.

```json
{"archiveId":"…","version":2,"purpose":{"id":"…","name":"캠핑"},"candidateCount":4,"purchasedItemId":"…",
 "restorable":true,"blockingReason":null,"activePurposeCount":12,"purposeLimit":30,
 "categoryReassignmentCount":1,"categoryReassignmentItemIds":["…"],"previewToken":"64 hex"}
```

현재 상태로 복원 결과를 평가한다. `blockingReason=PURPOSE_LIMIT_REACHED`(ACTIVE 목적 30개)이면 `restorable=false`, token null이다. `categoryReassignment*`는 snapshot 당시 custom category가 지금 삭제돼 재지정이 필요해질 상품이다. purpose 이름은 원래 목적 이름이다(수정된 기록 제목이 아님). token은 owner·기록 ID/version·목적 version·한도 판정·재지정 대상 ID(ID 순)의 SHA-256이다.

## ARC-08 전체 복원

`POST /v1/archives/{id}/restorations`, `Idempotency-Key` 필수, body `{"expectedVersion":2,"previewToken":"…"}`.

처리 순서: **owner 잠금 → receipt replay → 기록 → 목적 잠금 → 후보 전체 잠금(ID 순) → version → 한도 → token → 쓰기·receipt**. 404 `ARCHIVE_NOT_FOUND`, 409 `ARCHIVE_VERSION_CONFLICT`·`PURPOSE_LIMIT_REACHED`·`ARCHIVE_RESTORATION_CONFLICT`·`IDEMPOTENCY_KEY_REUSED`, 422 `INVALID_ARCHIVE_INPUT`.

목적·전체 후보 ACTIVE 전환, 재지정 전환, 구매 지정 제거(기록 삭제), 기록 목록 제거, 중복 쌍 재계산, receipt가 하나의 transaction이다. 취소된 job은 그대로 CANCELLED이며 새 job·outbox를 만들지 않는다.

```json
{"archiveId":"…","purpose":{"id":"…","version":5,"candidateCount":4,"membershipVersion":7},
 "restoredItemIds":["…"],"categoryReassignedItemIds":["…"]}
```

성공 200, 같은 key·같은 요청 replay 200 + `Idempotency-Replayed: true`(저장 당시 body).

## ARC-09 기록 전체 삭제

`DELETE /v1/archives/{id}` body `{"expectedVersion":2}`. 성공 204.

owner 잠금 → 삭제 receipt(같은 version이면 기록 조회 없이 204, 다르면 404) → 기록 → 목적·후보·사진 잠금 → version(409 `ARCHIVE_VERSION_CONFLICT`) → 쓰기. 후보 상품은 DELETED tombstone(사진 해제, 24시간 유예 뒤 OPS-01 정리), 목적은 DELETED, 기록·snapshot은 제거한다. 실행 취소·개별 후보 삭제·부분 복원은 없다.

## 경합

모든 명령은 owner 구조 잠금을 먼저 잡으므로 같은 owner의 B7/B8/B9 명령·Worker 반영·아카이브 명령은 직렬화된다. 잠금 순서는 owner → 목적 → 상품(ID 순) → 사진(ID 순) → job(상품 ID 순·job ID 순)으로 B7/B8과 같다. 복원과 삭제가 겹치면 먼저 commit한 쪽만 적용되고 나머지는 404(또는 자기 receipt replay)다. 제목 수정은 version을 올리므로 그 뒤 이전 version으로 보낸 복원·삭제는 409다.
