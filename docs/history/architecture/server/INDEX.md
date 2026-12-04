# Server 의사결정

- [B10 아카이브 전체 생명주기 구현 이력](b10-archive-lifecycle-implementation-2026-10-27.md) — ARC-01~09·V24·snapshot media 참조·archiveSummary · 실제 DB 테스트·경합·mutation 확인·전체 회귀 683 tests 681 통과/2 opt-in skip·독립 리뷰 Minor 2 반영·C11/B11 인계
- [B9 중복 비교와 선택 해소 구현 이력](b9-duplicate-resolution-implementation-2026-10-24.md) — 식별 값·Product cache(V22)·중복 쌍/receipt(V23)·DUP-01/02 · 664 tests 662 통과/2 opt-in skip·경합·독립 리뷰 Important 2 반영·C10/B10/B11 인계
- [B8 후보 이동과 영향 확인 삭제 구현 이력](b8-candidate-move-deletions-implementation-2026-10-24.md) — PUR-07/08(V20)·CAT-05/06·PUR-05/06(V21) 구현 · Task별 RED/GREEN·경합·608 tests 606 통과/2 opt-in skip·독립 리뷰 Minor 5·PR #24 재검토 결함 없음/B8 대상 50 tests 재실행 통과·C5/B10/B11 인계
- [B7 상품 사용자 변경 구현 이력](b7-item-mutations-implementation-2026-10-14.md) — ITEM-04~08·deletionImpact·V19, Task별 RED/GREEN·경합·569 tests 567 통과/2 opt-in skip·독립 리뷰 Important 1 반영·B8/B10/B11 인계
- [B7 상품 사용자 변경 문서 검토](b7-item-mutations-document-review-2026-10-14.md) — 3차 정적 검토 완료 · 기존 지적 5건 반영 확인·추가 지적 없음
- [B6 사용자 이미지 업로드 구현 이력](b6-media-upload-implementation-2026-10-13.md) — MEDIA-01·02·표시 URL·OPS-01 media 정리, 512 tests 510 통과/2 opt-in skip·독립 리뷰 Important 3·PR 리뷰 1~3차 반영·B7/B10/B11 인계
- [B5 비동기 분석·운영 복구 구현 이력](b5-analysis-runtime-implementation-2026-10-09.md) — 435 tests 433 통과/2 opt-in skip·독립 리뷰 Important 3+재등급 1 반영·B11 이관
- [B5 runtime·복구 착수 대조](b5-runtime-recovery-preparation-2026-10-09.md) — 현재 구현·확정 제약·정책 5건 확정
- [B4 상품 목록·홈 조회 구현 이력](b4-read-api-implementation-2026-10-07.md) — 10-09 전체344 통과/1 skip·실제 reader EXPLAIN·원본V15/V16 배포 job·실패 재시도 검증
- [B3 목적 구현·리뷰](b3-purpose-implementation-2026-10-07.md) — PUR-01~04·V13/V14·AI 목적 후보·입력 2,500·검증

- [B2 후속 리뷰 보완](b2-review-followup-2026-10-07.md) — 공용 fallback·확정 상태·FAILED stage·V12·후보 타입/codec·API 문서 분리

- [B2 카테고리 구현·리뷰](b2-category-implementation-2026-10-07.md) — CAT-01~04·V11·AI owner/stale 보호·피드백 보완·전체 검증

- [B2 작업 수신·카테고리 입력 기반](b2-category-foundation-2026-10-07.md) — 독립 worktree baseline·입력/parent registry·후속 정책 확정

## 초기 결정

- **확정**: 상품 저장 API는 비동기 분석 완료를 기다리지 않고 `PROCESSING` 상태를 즉시 응답한다.
- **확정**: Product metadata extraction과 AI classification은 background worker에서 처리한다.
- **확정**: Product와 사용자별 WishlistItem을 분리한다.
- **제안**: 초기 백엔드는 modular monolith로 시작하고 API와 Worker는 논리적 역할만 분리한다.
- **확정**: MVP 서버 프레임워크는 Ktor를 사용한다. Spring Boot는 재검토 가능한 대안이다.
- **확정**: PostgreSQL은 Neon, 인증은 Firebase Authentication을 사용한다.
- **확정**: API와 Worker는 Cloud Run의 Singapore 리전에 배포한다.
- **확정**: Transactional outbox와 Cloud Tasks가 인증된 HTTP Cloud Run Worker service에 분석 작업을 전달한다.
- **확정**: Outbox는 즉시 발행과 1분 Scheduler 복구를 결합하고, 분석은 최대 3회·30분 동안 재시도한다.
- **확정**: API는 1 vCPU·1 GiB·concurrency 20·minimum instance 1·maximum instance 3, Worker는 1 vCPU·1 GiB·concurrency 1·maximum instance 5로 시작한다. Cloud Tasks는 초당 1 dispatch·동시 5개로 시작한다.
- **확정**: MVP는 local과 production 환경만 운용한다. cloud staging은 production 통합 검증 위험이 반복될 때 재검토한다.
- **확정**: local은 Docker PostgreSQL, Firebase Auth Emulator, Cloud Tasks·OpenAI adapter fake, fixture HTTP server로 테스트한다.
- **확정**: production은 전용 GCP/Firebase project 하나와 별도의 production Neon project·database를 사용한다.
- **확정**: production secret은 Secret Manager에 두고 API·Worker·자동 호출자·CI/CD identity의 권한을 역할별로 최소화한다.
- **확정**: DB schema는 Git migration 파일로 관리하며 CI/CD의 별도 단계가 production Neon에 적용한 뒤 앱을 배포한다.
- **확정**: PostgreSQL migration은 Flyway와 versioned SQL 파일을 사용한다.
- **확정**: production migration은 전용 DB role로 실행하며 destructive·대량 변경 전 Neon branch·snapshot을 만들고 실패 시 앱 배포를 중단한다.
- **확정**: 평균 월 30,000원 비용은 GCP 20,000원 budget alert와 Neon 10,000원 목표 비용으로 나눠 관측하며 자동 서비스 중단은 하지 않는다.
- **확정**: Worker request timeout은 90초, Cloud Tasks task deadline은 105초로 시작하고 부하 시험으로 조정한다.
- **확정**: JS-rendered 사이트는 일반 extraction 실패·저품질일 때만 Playwright를 한 번 보조 실행하며, 실패는 직접 보완으로 넘긴다.
- **확정**: Playwright는 scale-to-zero browser Worker와 별도 Queue에서 실행해 일반 Worker와 격리한다.
- **확정**: browser Worker는 2 vCPU·2 GiB·concurrency 1·maximum instance 2, browser Queue는 초당 1 dispatch·동시 2개로 시작한다.
- **확정**: 출시 전에는 일반 200개(20개 burst 10회), JS 20개(4개 동시 5회), 30분 60개 혼합 안정성 시험을 fake·실제 외부 서비스로 나눠 수행하고 성공률·p95·backlog 회복 기준을 판정한다.
- **검토 예정**: 실제 부하·비용 측정에 따른 용량 조정, Worker·Cloud Tasks timeout과 비용 alert 기준.

- [ADR-002: MVP 서버 구현 언어는 Kotlin을 우선한다](ADR-002-kotlin-server-language.md)
- [ADR-003: MVP 서버 프레임워크로 Ktor를 채택한다](ADR-003-select-ktor.md)
- [ADR-007: API와 Worker 호스팅으로 Cloud Run을 채택한다](ADR-007-cloud-run-hosting.md)
- [ADR-008: Transactional outbox와 Cloud Tasks로 분석 작업을 전달한다](ADR-008-cloud-tasks-outbox-worker.md)
- [ADR-009: Outbox 발행과 분석 재시도·장기 실패 복구 정책을 확정한다](ADR-009-outbox-retry-recovery.md)
- [ADR-012: Cloud Run과 Cloud Tasks의 초기 용량을 균형형으로 시작한다](ADR-012-cloud-run-initial-capacity.md)
- [ADR-013: MVP는 local과 production 환경만 운용한다](ADR-013-environment-boundary.md)
- [ADR-014: local은 실제 PostgreSQL과 service adapter의 emulator·fake를 조합한다](ADR-014-local-integration-test-dependencies.md)
- [ADR-015: production은 전용 GCP/Firebase project와 전용 Neon database를 사용한다](ADR-015-production-project-and-database-boundaries.md)
- [ADR-016: production secret과 service identity를 역할별 최소 권한으로 분리한다](ADR-016-production-secrets-and-identities.md)
- [ADR-017: DB schema 변경은 별도 migration 단계로 관리한다](ADR-017-database-migration-operations.md)
- [ADR-018: Flyway와 versioned SQL 파일로 PostgreSQL migration을 관리한다](ADR-018-flyway-sql-migrations.md)
- [ADR-019: production migration은 전용 계정·사전 복구 지점·배포 중단으로 보호한다](ADR-019-production-migration-safety.md)
- [ADR-020: 평균 월 30,000원 비용은 단계적 alert와 지표 관측으로 관리한다](ADR-020-cost-observability-and-alerts.md)
- [ADR-021: Worker 분석은 90초, Cloud Tasks deadline은 105초로 시작한다](ADR-021-analysis-request-timeouts.md)
- [ADR-022: JS-rendered 상품 페이지는 Playwright를 제한적 보조 경로로 지원한다](ADR-022-playwright-best-effort-fallback.md)
- [ADR-023: Playwright는 별도 browser Worker에서 실행한다](ADR-023-browser-worker-isolation.md)
- [ADR-024: browser Worker는 2 vCPU·2 GiB와 동시 2개로 시작한다](ADR-024-browser-worker-capacity.md)
- [ADR-026: 출시 전 서버 체력 시험은 세 가지 대표 시나리오로 수행한다](ADR-026-release-load-test-scenarios.md)

## 기술 설계 체크포인트

- [2026-10-04 와이어프레임 기준 서버 정밀 검토](technical-design-checkpoint-2026-10-04.md) — 검토 완료 · 설계 제안
- [2026-09-19 인프라 설계 체크포인트](technical-design-checkpoint-2026-09-19.md) — 진행 중
- [2026-09-15 인프라 설계 체크포인트](technical-design-checkpoint-2026-09-15.md) — 대체됨
- [2026-09-13 기술 설계 체크포인트](technical-design-checkpoint-2026-09-13.md) — 대체됨

추가 결정은 `ADR-번호-제목.md` 형식으로 이 폴더에 기록한다.

- [MVP API 구현 순서 결정](api-implementation-sequencing-2026-10-04.md) — 37개 API 최초 배정·자원 의존 순서·단계 통과 조건

- [B0 Task 1 상태 정책 구현](b0-task-1-state-policy-2026-10-05.md) — server 브랜치 분리·상태별 허용 행동·단위/회귀 검증

- [DB 테스트 호스트 준비 대기](db-test-host-readiness-2026-10-05.md) — 기존 연결 실패 해소·공통 fixture·전체 회귀

- [B0 Task 2 공통 API 응답 구현](b0-task-2-api-contract-2026-10-05.md) — 요청 ID·공개 오류·DTO·가격 정밀도

- [B0 Task 3 상태·실행 스키마 구현](b0-task-3-state-schema-2026-10-05.md) — V7 업그레이드·데이터 보존·사용자 범위 조회

- [B0 Task 4 원자 claim·쓰기 보호](b0-task-4-analysis-claim-2026-10-05.md) — item→job 잠금·실행 token·DB 시각·경합 검증

- [B0 Task 5 중간 결과·AI 예산 claim 연결](b0-task-5-pending-claims-2026-10-05.md) — stale 저장 차단·후보 snapshot·실제 비용 정산

- [B0 Task 6 Worker 최종 반영](b0-task-6-final-results-2026-10-05.md) — 사용자 값·검토 보호·최종 version·fallback·503/204 경합 검증

- [B0 Task 7 lease 기반 복구](b0-task-7-lease-recovery-2026-10-05.md) — 만료 token 폐기·현재 상품 재검증·동시 복구·예산 보존

- [B0 Task 8 IO와 자원 수명](b0-task-8-runtime-resources-2026-10-05.md) — 역할 pool·client 재사용·종료 gate·실제 발행과 취소

- [B0 전체 구현·검증 기록](b0-foundation-implementation.md) — Task 1~9·전체 회귀·쓰기 감사·legacy rollout·B1 인계

- [B0 외부 리뷰 보완](b0-review-hardening-2026-10-05.md) — 시간 상한·동시 발행·오류 관측·DB 시각·PENDING 복구 설계

- [B0 후속 리뷰 보완](b0-followup-review-2026-10-06.md) — queue claim·LLM 마감·예산 계약·최종 version 복구·DB 시각·중복 저장 정리

- [B1 상품 상세·생성 응답 구현](b1-item-read-and-create-2026-10-06.md) — owner 조회·공통 mapper·공유 시각·신규 event 지정 발행·190개 전체 회귀

- [B1 리뷰 경계 보완](b1-review-boundaries-2026-10-06.md) — 생성 snapshot·HTTP presenter·명시 주입·실패 enum·UTC/JDBC·200개 회귀

- [B1 코드 리뷰 후속 보완](b1-code-review-followup-2026-10-06.md) — URL 인코딩·길이 상한·생성 결과 타입·발행 실패 원인 보존

- [B1 2차 코드 리뷰 후속 보완](b1-second-review-followup-2026-10-07.md) — 즉시 발행 실패 로그·생성 시점 loopback 정규화·failure code 공개 플래그 제거
