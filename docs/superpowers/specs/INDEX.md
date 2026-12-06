# 설계 spec

- [저비용 OpenAI 분류](2026-09-19-openai-low-cost-classification-design.md) — 분류 모델·출력·예산
- [MVP 서버 운영과 평가](2026-09-22-mvp-server-operation-and-evaluation-design.md) — 서버 운영·AI 평가·browser fallback
- [클라이언트 구현 로드맵](2026-10-05-client-implementation-roadmap-design.md) — 서버 계약과 KMP 구현 단계
- [B3 목적 관리](2026-10-07-b3-purpose-management-design.md) — 목적 조회·생성·편집·AI 후보
- [B4 상품 목록·홈 조회](2026-10-07-b4-read-api-design.md) — scope·group·anchor·cursor·snapshot·인덱스
- [C4 상품 상세·분석 중·웹뷰](2026-10-09-client-c4-product-detail-design.md) — 상세 Presenter·로컬 대기 삭제·목적 표시 캐시·웹뷰 탐색
- [C5 카테고리 탭·목록·선택 시트](2026-10-14-client-c5-category-design.md) — 확정 · CAT-01~04·ITEM-02·공유 요소 전환 ([설계 피드백](../../history/architecture/client/c5-category-design-review-2026-10-14.md))
- [B5 비동기 분석·운영 복구](2026-10-09-b5-analysis-runtime-recovery-design.md) — 구현 완료 · 합산 재시도 예산·metadata·canonical·egress proxy·maintenance·PENDING 복구
- [B6 사용자 이미지 업로드](2026-10-12-b6-media-upload-design.md) — 구현 완료 · JPEG 5MiB·signed PUT 직접 업로드·15분 intent·completion 검증·표시 URL·24시간 미참조 정리
- [B7 상품 사용자 변경](2026-10-14-b7-item-mutations-design.md) — 구현 완료 · 편집·직접 보완·검토·삭제·재분석·deletionImpact·잠금/오류 순서

- [C6 목적 화면 설계 — PUR-01~04·목록 전체 재조회·머리 시트·생성·편집](2026-10-24-client-c6-purpose-design.md) — #23 MERGED `896fbc2`
- [B8 후보 이동과 영향 확인 삭제 설계](2026-10-24-b8-candidate-move-deletions-design.md) — B8a/b/c 계약·원자성·삭제 재검증 · 구현 완료
- [C7 홈·연속 처리·목록 anchor 설계 — HOME-01/02·ITEM-02 window·카드 모션](2026-10-24-client-c7-home-review-flow-design.md) — 구현·로컬 검증 완료, 실서버 미검증 ([기록](../../history/architecture/client/c7-home-review-flow-implementation-2026-10-24.md))
- [B9 중복 비교와 선택 해소 설계](2026-10-24-b9-duplicate-resolution-design.md) — 식별 기준·Product cache·쌍 bases/kind 계산·DUP-01/02 · 구현 완료
- [C8 상품 변경 흐름 설계 — ITEM-04~08·MEDIA-01/02·편집·보완·삭제·연속 처리 저장](2026-10-27-client-c8-item-mutations-design.md) — 구현·로컬 검증 완료(실서버 미검증)
- [B10 아카이브 전체 생명주기 설계](2026-10-27-b10-archive-lifecycle-design.md) — V24 기록·snapshot·전체 후보 token·복원 재지정/중복 재계산·삭제 범위 · 구현 완료(PR 미병합)
- [자동 PR 리뷰 설계](2026-12-02-auto-pr-review-design.md) — 구현 완료(병합 대기) · Actions + claude-code-action·영역별 리뷰어·지적별 검증·재리뷰·권한 제한 ([ADR-031](../../history/architecture/repository/ADR-031-auto-pr-review.md))
