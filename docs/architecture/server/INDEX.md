# Server Architecture Index

| 주제 | 문서 |
| --- | --- |
| modular monolith, API, Worker 경계 | [overview.md](overview.md) |
| 로컬 전체 테스트·JDK/container 환경·Testcontainers socket 선택 | [local-test-environment.md](local-test-environment.md) |
| Product metadata 추출·canonical·DNS 실패·browser egress proxy | [extraction-pipeline.md](extraction-pipeline.md) |
| 와이어프레임 기반 제품 API·데이터 모델·구현 순서 제안 | [mvp-product-api-design.md](mvp-product-api-design.md) |
| 전체 화면·행동과 API 37개 대응, 최소 입출력·현재 구현 상태 | [mvp-api-inventory.md](mvp-api-inventory.md) |
| API 37개 구현 묶음·실행 순서·선행 조건·통과 기준 | [mvp-api-implementation-order.md](mvp-api-implementation-order.md) |
| 완료된 B0 구현 계획·변경 파일·실패/통과 검증 | [B0 구현 계획](../../superpowers/plans/2026-10-04-b0-server-foundation.md) |
| 상품 상태·허용 행동·공통 DTO·공개 오류 계약 | [wishlist-item-state-api.md](../wishlist-item-state-api.md) |
| 상품 상태·claim·중간/최종 쓰기 보호·lease 복구·AI 예산 경계 | [wishlist-state-persistence.md](wishlist-state-persistence.md) |
| B1 생성·상세와 B4 목록·홈·cursor/window·오류 계약 | [wishlist-item-read-api.md](wishlist-item-read-api.md) |
| CAT-01~04 클라이언트 계약·요청/응답 예시·오류 | [category-management-api.md](category-management-api.md) |
| 카테고리 AI 후보·snapshot·stale·토큰 단계 | [category-ai-candidates.md](category-ai-candidates.md) |
| PUR-01~04 클라이언트 계약·요청/응답 예시·오류 | [purpose-management-api.md](purpose-management-api.md) |
| AI 목적 후보·snapshot v3·T0~T7 단계·판단/판단 없음 | [purpose-ai-candidates.md](purpose-ai-candidates.md) |
| MEDIA-01·02 클라이언트 계약·한도·오류·표시 URL·local 저장소·정리 | [media-upload-api.md](media-upload-api.md) |
| ITEM-04~08 편집·보완·검토·삭제·재분석 계약·오류·deletionImpact | [wishlist-item-mutation-api.md](wishlist-item-mutation-api.md) |
| B10 구현·검증·경합·결정·C11/B11 인계 | [B10 구현 기록](../../history/architecture/server/b10-archive-lifecycle-implementation-2026-10-27.md) |
| B9 구현·검증·경합·결정·C10/B10/B11 인계 | [B9 구현 기록](../../history/architecture/server/b9-duplicate-resolution-implementation-2026-10-24.md) |
| B8 구현·RED/GREEN·경합·결정·PR #24 재검토 | [B8 구현 기록](../../history/architecture/server/b8-candidate-move-deletions-implementation-2026-10-24.md) |
| B7 구현·RED/GREEN·경합·회귀·B8/B10/B11 인계 | [B7 구현 기록](../../history/architecture/server/b7-item-mutations-implementation-2026-10-14.md) |
| B6 구현·RED/GREEN·리뷰·검증·B7/B10/B11 인계 | [B6 구현 기록](../../history/architecture/server/b6-media-upload-implementation-2026-10-13.md) |
| B3 구현·정책 확인·리뷰·검증 | [B3 구현 기록](../../history/architecture/server/b3-purpose-implementation-2026-10-07.md) |
| B2 새 worktree baseline·입력 기반·리뷰·검증 경계 | [B2 준비 기록](../../history/architecture/server/b2-category-foundation-2026-10-07.md) |
| B2 후속 리뷰·공용 fallback·V12·후보 구조 정리 | [후속 리뷰 기록](../../history/architecture/server/b2-review-followup-2026-10-07.md) |
| B2 구현·제품 답변·회귀·리뷰 보완 | [B2 구현 기록](../../history/architecture/server/b2-category-implementation-2026-10-07.md) |
| B1 구현·TDD·migration/경합·전체 회귀 결과 | [B1 구현 기록](../../history/architecture/server/b1-item-read-and-create-2026-10-06.md) |
| B1 리뷰의 생성 snapshot·의존성·입력 경계·실패 enum 보완 | [B1 리뷰 기록](../../history/architecture/server/b1-review-boundaries-2026-10-06.md) |
| 요청 IO·역할별 DB pool·client 재사용·종료 gate·B5 browser/maintenance 역할 | [runtime-resources.md](runtime-resources.md) |
| B0 전체 회귀·쓰기 감사·legacy rollout·B1 인계 | [완료 기록](../../history/architecture/server/b0-foundation-implementation.md) |
| B5 maintenance·오래된 PENDING·queue 소진·미발행 outbox 복구 | [analysis-pending-recovery.md](analysis-pending-recovery.md) |
| B0 외부 리뷰의 실행 시간·동시 발행·오류·복구 보완 | [보완 기록](../../history/architecture/server/b0-review-hardening-2026-10-05.md) |
| B0 후속 리뷰의 queue claim·LLM 예산/마감·최종 version 복구·DB 시각 | [후속 기록](../../history/architecture/server/b0-followup-review-2026-10-06.md) |

- [B4 상품 목록·홈 조회 설계](../../superpowers/specs/2026-10-07-b4-read-api-design.md) — 조회3개·공통 판정·snapshot·V15 구현·320 통과/1 skip
- [B10 아카이브 생명주기 API](archive-lifecycle-api.md) — ARC-01~09 종료 확인·snapshot·기록 조회·제목·전체 복원/삭제 계약·경합 · 아홉 API 구현
- [B9 중복 비교와 선택 해소 API](duplicate-resolution-api.md) — 식별 기준·쌍 kind·DUP-01/02·Product cache 계약 · 두 API 구현
- [B8 후보 이동과 영향 확인 삭제 API](candidate-move-deletion-api.md) — PUR-07/08·CAT-05/06·PUR-05/06 계약 · 여섯 API 구현
- [B8 구현 전 계약 검토](b8-contract-review-2026-10-24.md) — 반영 완료·수정본 재검토 추가 지적 없음 · 삭제 replay 순서·분석 단계별 검증·영향 페이지·공개 응답
