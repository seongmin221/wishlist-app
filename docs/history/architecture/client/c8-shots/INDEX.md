# C8 화면 확인

[구현·검증 기록](../c8-item-mutations-implementation-2026-10-27.md)의 화면 근거다. 보드 원본은 `design/handoff/screens/shots/`의 FProductDetail·FProductEdit·FProductFill·FProductFillEdit·FProductPurposeSheet·FProductCategoryPicker·FProductDeleteConfirm·FProductProcessing·FHomeReviewFlow·FHomeFillFlow `{L,D}.png`다. 픽셀 자동 비교가 아니라 보드와 나란히 보는 육안 비교이며, 기기 논리 크기는 보드 390×844와 다르다(Android 1080×2340 Pixel 5 API 30 에뮬레이터, iOS 402×874pt iPhone 17 Pro 시뮬레이터). 파일명 끝 `-L`은 라이트, `-D`는 다크다.

- 두 플랫폼 모두 DEBUG Fake 시드다. iOS는 UI 자동 조작 도구가 없어 DEBUG 전용 `-wl.c8.screen <state>`로 실제 owner를 몰아 상태를 열었다. 모션은 정지 화면으로만 봤다.
- 시드 값이 보드 예시와 다르다(예: 첫 확인 카드에 목적이 없음). 보드에 없는 상태(업로드 중·실패 패널·사진 선택 메뉴·삭제 영향 읽는 중·마지막 결정 저장 중)는 구현 기본값이다.
- 한쪽만 있는 파일은 해당 플랫폼에서만 촬영했다.

## Android (`android/`)

### 상품 상세·편집

| 파일 | 설명 |
| --- | --- |
| `detail-menu-{L,D}` | FProductDetail, ⋯ 메뉴(편집·삭제) |
| `detail-edit-{L,D}` | FProductEdit: 밑줄 입력, `사진 변경`, 화살표 줄, 취소/저장 |
| `discard-{L,D}` | "변경 사항을 버릴까요?" 계속 편집 / 버리기 |
| `notice-409-{L,D}` | 409 `CHANGED_ELSEWHERE` 안내, 사용자가 바꾼 이름 유지 |
| `purpose-sheet-{L,D}` | FProductPurposeSheet: 행·`+ 새 목적 만들기`·`목적 연결 해제` (D는 테스트 중 만든 목적도 보임) |
| `purpose-create-L` | 목적 시트 안의 C6 만들기 폼(뒤로·닫기) |

### 정보 보완

| 파일 | 설명 |
| --- | --- |
| `fill-{L,D}` | FProductFill: 점선 사진 칸, 안내 카드, 안내 문구, 점선 줄 |
| `fill-edit-{L,D}` | FProductFillEdit: 이름 입력(placeholder), 카테고리, 목적, 취소/저장 |
| `fill-photo-L` | 사진을 고른 뒤 점선 칸이 사진 틀로 바뀐 보완 편집 |
| `fill-reanalyze-{L,D}` | `다시 분석` pill이 보이는 보완 카드(재분석 가능 항목) |
| `fill-reanalyzed-{L,D}` | `다시 분석` 뒤 분석 중 화면 |

### 사진

| 파일 | 설명 |
| --- | --- |
| `photo-choice-L` | 사용자 사진이 있을 때 `사진 변경` 선택 메뉴(보관함에서 고르기 / 고른 사진 빼기) |
| `photo-uploading-{L,D}` | 고른 사진 기기 미리보기와 "사진을 올리는 중" 배지 |
| `detail-photo-waiting-L` | 사진 인코딩 중 상세 편집: `저장`은 진행 표시로 잠기고 `사진 변경`은 숨음(`417ec42`) |
| `photo-failed-real-{L,D}` | MEDIA-01 실제 Fake 실패 뒤 실패 패널(되돌리기 / 다시 시도) |

### 삭제·분석 중

| 파일 | 설명 |
| --- | --- |
| `delete-help-{L,D}` | FProductDeleteConfirm, 도움말 펼침과 목적 영향 줄(후보 4개 남음) |
| `delete-failed-L` | 삭제 실패 "삭제하지 못했어요" 알림 |
| `processing-menu-L` | 분석 중 상품의 ⋯ 메뉴(삭제만) |
| `processing-delete-help-L` | 분석 중 삭제 확인, "아직 목적에 연결되지 않은 …" 도움말 |

### 연속 처리

| 파일 | 설명 |
| --- | --- |
| `flow-review-{L,D}` | FHomeReviewFlow 1/3, `변경` 활성, C7 임시 안내 줄 없음 |
| `flow-purpose-sheet-{L,D}` | 카드 `변경`에서 연 목적 시트 |
| `flow-review-draft-{L,D}` | 카테고리·목적을 카드 초안으로 바꾼 카드(둘 다 바꾸면 AI 안내 줄이 빠짐) |
| `flow-review-returned-{L,D}` | ITEM-08 실패로 카드가 맨 앞에 돌아오고 안내가 보임 |
| `flow-review-saving-{L,D}` | 마지막 던지기 뒤 "마지막 결정을 저장하고 있어요" |
| `flow-review-summary-{L,D}` | 요약 `확정 n · 보류 n` |
| `flow-fill-{L,D}` | FHomeFillFlow, `다시 분석하기`가 있는 카드 |
| `flow-fill-photo-{L,D}` | 보완 카드의 사진 미리보기와 업로드 중 표시 |
| `flow-fill-errors-{L,D}` | `저장하고 다음` 뒤 이름·카테고리 입력 오류 |
| `flow-fill-summary-{L,D}` | 요약 `저장 1 · 건너뜀 1 · 다시 분석 1` |

## iOS (`ios/`)

### 상품 상세·편집

| 파일 | 설명 |
| --- | --- |
| `detail-menu-{L,D}` | FProductDetail, ⋯ 메뉴(편집·삭제) |
| `detail-edit-{L,D}` | FProductEdit: 밑줄 입력, `사진 변경`, 화살표 줄, 취소/저장 |
| `discard-confirm-{L,D}` | "변경 사항을 버릴까요?" 계속 편집 / 버리기 |
| `conflict-notice-{L,D}` | 409 안내, 사용자가 바꾼 브랜드 유지·다른 곳의 이름 반영 |
| `save-failed-notice-{L,D}` | 오프라인 저장 실패 안내, 초안 유지 |
| `purpose-sheet-{L,D}` | FProductPurposeSheet: 아이콘 타일·라디오·새로 만들기·연결 해제 |
| `category-picker-{L,D}` | 편집에서 연 C5 카테고리 시트 |

### 정보 보완

| 파일 | 설명 |
| --- | --- |
| `fill-{L,D}` | FProductFill: 점선 사진 칸, 안내 카드, 점선 줄 |
| `fill-edit-{L,D}` | FProductFillEdit: 인라인 이름 입력, 카테고리·목적 줄, 취소/저장 |
| `fill-saved-L` | 보완 저장(ITEM-07) 뒤 일반 상세로 바뀐 화면 |
| `fill-reanalyze-{L,D}` | `다시 분석`이 보이는 보완 보기 |
| `fill-reanalyze-done-{L,D}` | `다시 분석` 뒤 분석 중 화면 |

### 사진

| 파일 | 설명 |
| --- | --- |
| `photo-picker-L` | `simctl addmedia` 사진이 보이는 시스템 PhotosPicker |
| `photo-uploading-{L,D}` | 기기 미리보기 위 업로드 스피너 |
| `photo-failed-{L,D}` | KMP가 거절하는 byte로 만든 실패 패널(되돌리기 / 다시 시도) |
| `photo-failed-real-{L,D}` | MEDIA-01 실제 Fake 실패 뒤 실패 패널 |
| `photo-retry-saved-L` | 다시 시도 → 저장 뒤 DEBUG media host가 준 사진 |
| `photo-saved-media-host-L` | 저장된 사용자 사진이 DEBUG media host로 표시됨 |

### 삭제·분석 중

| 파일 | 설명 |
| --- | --- |
| `delete-confirm-help-{L,D}` | FProductDeleteConfirm, 도움말 펼침과 목적 영향 |
| `processing-menu-{L,D}` | 분석 중 상품의 ⋯ 메뉴(삭제만) |

### 연속 처리

| 파일 | 설명 |
| --- | --- |
| `flow-review-{L,D}` | 확인 카드 1/3, `변경` 활성, 임시 안내 줄 없음 |
| `flow-review-changed-{L,D}` | 카테고리·목적을 카드 초안으로 바꾼 카드 |
| `flow-review-category-{L,D}` | 카드에서 연 C5 카테고리 시트 |
| `flow-review-purpose-{L,D}` | 카드에서 연 목적 시트 |
| `flow-review-failed-{L,D}` | ITEM-08 실패로 카드가 맨 앞에 돌아오고 안내가 보임 |
| `flow-review-saving-{L,D}` | "마지막 결정을 저장하고 있어요" |
| `flow-review-done-{L,D}` | 요약 `확정 2 · 보류 1` |
| `flow-fill-{L,D}` | 보완 카드, 입력 활성 |
| `flow-fill-input-{L,D}` | 이름·카테고리 입력과 업로드한 사진 미리보기 |
| `flow-fill-error-{L,D}` | 카테고리 없이 저장해 입력 오류가 보임 |
| `flow-fill-reanalyze-{L,D}` | `다시 분석하기`와 "또는 직접 입력" |
| `flow-fill-done-{L,D}` | 요약 `저장 1 · 건너뜀 1 · 다시 분석 1` |
