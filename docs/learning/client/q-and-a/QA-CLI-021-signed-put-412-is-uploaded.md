# QA-CLI-021: 사진 signed PUT이 412를 받으면 왜 실패가 아니라 업로드됨으로 보는가?

> 확인 날짜: 2026-10-27 · C8 Task 2 · 구현: `RemoteMediaObjectStore`, `PhotoUploader`, `FakeMediaObjectStore` · 계약: [사용자 이미지 업로드 API](../../../architecture/server/media-upload-api.md) · 기록: [C8 구현 기록](../../../history/architecture/client/c8-item-mutations-implementation-2026-10-27.md)

**질문:** 저장소 PUT이 412(`x-goog-if-generation-match: 0` 위반, 객체가 이미 있음)를 돌려주는데 왜 성공으로 처리하고, 다른 재시도 규칙은 무엇이 다른가?

**답변:**

- **객체는 media마다 한 번만 쓰인다.** signed headers의 generation-match 0은 덮어쓰기를 막는다. 412는 앞선 PUT이 응답만 잃고 이미 객체를 만들었다는 뜻이다. 어차피 MEDIA-02가 서버에서 객체를 읽고 검증하므로 내용이 틀리면 그때 `MEDIA_INVALID_IMAGE`로 드러난다. 그래서 412를 실패로 보면 사용자는 같은 사진으로 새 key부터 다시 해야 한다.
- **재시도 규칙은 원인마다 다르다.**
  - PUT의 NETWORK·SERVER 실패는 같은 URL로 최대 2회 다시 보낸다.
  - completion 409 `MEDIA_OBJECT_MISSING`은 PUT을 다시 한 뒤 completion을 한 번 더 부른다.
  - 410 `MEDIA_UPLOAD_EXPIRED`·422 `MEDIA_INVALID_IMAGE`는 새 key로 처음부터 한 번.
  - 503 `MEDIA_BUSY`는 `Retry-After`를 1~10초로 제한해 최대 2회 기다린다. 서버가 보낸 값을 그대로 기다리면 대기가 끝없이 길어질 수 있다.
  - 429와 `SESSION_CHANGED`는 재시도하지 않고 그대로 실패한다.
- **계정이 바뀌면 PUT도 멈춘다.** 매 PUT 직전에 현재 세션이 요청 snapshot과 같은지 확인한다. PUT에는 인증 헤더가 없어 서버가 계정을 막아 주지 못하기 때문이다.
