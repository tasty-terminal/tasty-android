# Android 네트워크 접근 기능: 정해진 것

이 문서는 Android 앱의 네트워크 접근(SSH 프로필, 원격 Git·파일, 원격 Tasty 연동)에서 정해진 것만 적는다. 화면 설계는 없다. 코드가 정본인 값(도구 판, Gradle 작업 인자)은 코드와 README "Rust core"를 본다.

## 1. 결정 표

| 번호 | 내용 | 출처 |
|---|---|---|
| 전제 | 레포 지침 [`CLAUDE.md`](../../CLAUDE.md) "역할". 전용 채널 금지는 파일·Git 경로의 규칙이다. 5.4의 요청 채널은 원격 Tasty 연동을 위해 tasty-network가 주는 채널이며 파일·Git에는 쓰지 않는다 | 레포 지침 |
| A1 | 앱을 열면 로컬 터미널 하나, 상단 탭바에 탭 하나, 탭바 오른쪽 위 메뉴 버튼 | 사용자 결정 2026-11-11 |
| SSH 백엔드 | 모바일 SSH는 tasty-network의 내장(russh) 백엔드를 쓴다. 내장 백엔드는 OpenSSH 설정·키·known_hosts 형식을 같은 뜻으로 읽고, exec 채널과 SFTP도 지원한다 | 사용자 요청 2026-11-27 |
| handshake v2 | v2는 v1 상대를 거절한다. 마이그레이션은 지원하지 않는다. Android attach는 tasty-network로 전환한 데스크톱 Tasty에만 붙는다. 앱과 데스크톱은 호환되는 프로토콜(handshake v2, wire 형식)을 쓰면 되고, 같은 tasty-network 태그일 필요는 없다 | 사용자 요청 2026-11-27, 호환 조건은 사용자 확인 2026-12-11 |
| U2 | 원격 Tasty는 목록·상태를 먼저 하고, 화면 attach는 다음 단계에서 한다 | 사용자 결정 2026-11-27 |
| U3 | 앱에서 Ed25519 키를 만들어 Android Keystore의 AES 키로 감싸 저장한다. 기존 개인 키 가져오기와 공개키 복사 화면을 둔다. 비밀번호는 저장하지 않고 매번 묻는다 | 사용자 결정 2026-11-27 |
| U4 | 접속 프로필은 앱의 `ssh/config`(OpenSSH 형식, UI 편집과 붙여넣기 가져오기)이고, Tasty 전용 값은 앱 고유 파일에 둔다 | 사용자 결정 2026-11-27 |
| U5 | 연결은 앱이 앞에 있을 때만 유지한다. 백그라운드 지속 연결을 실제로 제공하는 단계에서 다시 묻는다 | 사용자 결정 2026-11-27 |
| U6 | Git 정보는 읽기만 한다. status·log·diff에 worktree 정보(worktree가 몇 개이고 어디에 있는지)를 더한다. 쓰기는 없다. 브랜치 목록 화면은 범위에 없다 | 사용자 결정 2026-11-28 |
| U7 | 뷰어는 공식 플러그인이 지원하는 형식만 연다. 지금은 Markdown·이미지·HTML이고, 공식 플러그인이 지원하는 형식이 늘면 따라 늘린다. 이미지는 보기만 한다 | 사용자 결정 2026-11-28 |
| U8 | 텍스트 편집과 파일 관리(새 폴더·이름 바꾸기·지우기·기기 파일 업로드)를 넣는다 | 사용자 결정 2026-11-28 |
| U9 | 대화형 원격 SSH 터미널을 넣는다. 첫 판은 앱이 뒤로 가면 셸이 끊긴다(U5) | 사용자 결정 2026-11-28 |
| U10 | 라이선스 고지는 앱 안의 한 장짜리 고지 화면으로 보인다. 같은 고지 파일을 릴리스에도 붙인다 | 사용자 결정 2026-11-28 |
| R1 | 바인딩 크레이트 `tasty-net-ffi`는 tasty-network에 두고, 앱 cdylib에 rlib으로 링크해 ABI별 `.so` 하나로 싣는다. Kotlin 생성은 앱 Gradle 작업이 라이브러리 모드로 한다. UniFFI 판은 tasty-network가 고정하는 판을 두 레포가 함께 쓴다 | 사용자 결정 2026-11-27 |
| R3 | tasty가 두 가지를 준다. (B) attach 도메인 메시지·descriptor의 serde 타입만 담은, Android에서 빌드되는 크레이트 `tasty-attach-protocol`. (A) 읽기 전용 원자 메서드 `workspace.overview` | tasty 쪽 결정 2026-11-27 |
| SSH 파일 계약 | 앱의 `ssh/` 폴더를 `~/.ssh`로 본다. OpenSSH도 모르는 지시어는 거절한다. `@cert-authority` 줄은 1단계에서 믿지 않는다. 호스트 키 확인 콜백은 `StrictHostKeyChecking ask`일 때 부르고, `accept-new`는 묻지 않고 기록한다. 바뀐 키·폐기된 키는 `accept-new`·`ask`에서도 거절한다 | tasty-network 결정 2026-11-27 |
| iOS | 구조만 iOS가 가능하게 둔다. 이 레포는 iOS 앱을 만들지 않는다. tasty-network 쪽 바인딩 경계(`staticlib`, Swift 생성)는 그 레포가 맡는다 | 사용자 결정 |

## 2. 층 구조

위에서 아래로 다섯 층이다.

| 층 | 내용 | 자리 |
|---|---|---|
| 화면 | Compose 화면(A1 탭바, 프로필·Explorer·Git·원격 Tasty·연결 상태 화면) | `app/` |
| 상태 | Kotlin 저장소(repository)와 ViewModel. 막히는 Rust 호출을 화면 스레드 밖에서 부른다 | `app/` |
| 생성 바인딩 | UniFFI가 만든 Kotlin. 앱 크레이트의 패키지는 `dev.tasty.android.core`다. Rust 라이브러리는 JNA로 싣는다 | 빌드 산출물(커밋하지 않는다) |
| 앱 Rust | 앱 cdylib `tasty-mobile-core`. ABI마다 Rust cdylib 하나(`libtasty_mobile_core.so`)를 싣는다. `tasty-net-ffi`의 cdylib 사본은 빌드에서 걸러 싣지 않는다. JNA는 자기 네이티브 라이브러리를 따로 싣는다 | `rust/tasty-mobile-core` |
| 공유 Rust | rlib으로 링크하는 크레이트: `tasty-terminal`(로컬 터미널), `tasty-net-ffi`와 그 아래 tasty-network 코어, tasty의 `tasty-attach-protocol` | 다른 레포, git 의존 |

한 cdylib으로 묶는 근거: UniFFI 라이브러리 모드는 한 cdylib에 링크된 UniFFI 크레이트 전부의 바인딩을 한 번에 만든다. 그래서 앱 export와 tasty-network export를 `.so` 하나에서 함께 생성하고 부를 수 있다. Rust 표준 라이브러리와 전역 상태도 한 벌만 실린다.

계약(R1 판정 기준):

1. 앱과 tasty-network 양쪽의 export가 최종 `.so`에 남아 있고, 생성된 Kotlin에서 호출된다. 양쪽 생성 Kotlin이 싣는 네이티브 라이브러리 이름이 `tasty_mobile_core` 하나다.
2. 앱의 UniFFI 크레이트와 생성기는 tasty-network가 `tasty-net-ffi`에서 고정한 UniFFI 판과 같은 판을 쓴다. 맞추는 일은 앱 몫이다. 판을 올릴 때는 두 레포가 함께 올린다.
3. 앱 작업 공간 안의 모든 tasty-network 의존이 같은 rev를 가리킨다. 데스크톱 Tasty와는 같은 rev가 아니라 호환되는 프로토콜이 조건이다(결정 표 handshake v2).
4. 최종 Android 배포 빌드의 앱 전체 일반 의존 그래프에서 tasty-network의 `system-ssh` feature가 꺼져 있고, tasty-network `docs/design/mobile.md` "의존 쪽 검사"의 앱 최종 의존 그래프 기준을 통과한다. CI가 이 계약을 본다(`.github/workflows/ci.yml`).

다른 프로그램 실행 금지는 tasty-network 경계의 규칙이다. 앱의 로컬 터미널 PTY(`tasty-terminal`이 쓰는 `portable-pty`)는 그 규칙의 대상이 아니다.

## 3. 바인딩 크레이트 위치 (R1)

- `tasty-net-ffi`는 tasty-network 레포에 둔다. 앱은 자기 cdylib `tasty-mobile-core`에 그 크레이트를 rlib으로 링크한다.
- Kotlin 생성은 앱 Gradle 작업이 라이브러리 모드로 한다. tasty-network는 Gradle, AAR 묶기, 앱 서명을 갖지 않는다.
- tasty-network 의존은 git 의존의 `rev` 고정으로 쓴다. rev를 올리는 절차의 정본은 README "Rust core"다.

## 4. 빌드 연결

- Gradle 작업 `cargoNdkBuildDebug`(debug 변형, debug 프로필)와 `cargoNdkBuildRelease`(release 변형, release 프로필)가 `rust/`에서 `tasty-mobile-core`를 ABI별로 빌드하고, ABI마다 `libtasty_mobile_core.so`만 출력 폴더로 복사한다. 그 파일이 없으면 실패한다.
- Gradle 작업 `uniffiBindgenDebug`·`uniffiBindgenRelease`가 같은 변형의 그 `.so`로 Kotlin을 생성한다. 생성기는 workspace 안의 `uniffi-bindgen` 크레이트라 따로 설치하지 않는다. 생성된 Kotlin은 커밋하지 않는다.
- ABI는 64비트 둘(`arm64-v8a`·`x86_64`)만 쓴다. NDK API 수준은 29이고 앱 `minSdk`와 같다. tasty-network의 Android target과 같은 값이다.
- Rust는 debug 변형(단위·기기 시험 포함)에서는 debug 프로필로, release 변형에서만 release 프로필로 빌드한다. debug 변형의 터미널이 느린 것은 빠른 개발 빌드를 위해 받아들인 대가이고, 빠른 터미널이 필요하면 release 변형을 직접 빌드한다(`./gradlew assembleRelease`).

## 5. 네트워크 기능

### 5.1 SSH 연결 프로필

- 프로필 형식(U4): 앱 저장소의 `ssh/config`(OpenSSH 형식). 앱 UI로 편집하고, 데스크톱 `~/.ssh/config`를 붙여 넣어 가져올 수 있다. Tasty 전용 값(원격 `tasty` 실행 파일 경로 등)은 앱 고유 파일에 둔다.
- 키와 비밀(U3): 감싼 개인 키는 앱이 풀어 메모리 바이트로 라이브러리에 넘긴다.
- 내장 백엔드가 읽는 자리: 앱 내부 저장소의 `noBackupFilesDir` 아래 OpenSSH 형식 파일. 앱은 tasty-network의 `SshSetup { home, ssh_dir, settings }`에 `ssh_dir`로 앱의 `ssh/`를, `home`으로 같은 폴더 아래 빈 `ssh-home` 폴더를 넘긴다.

### 5.2 내장 SSH exec

- Git 정보는 원격에서 `git` 명령을 exec 채널로 실행해 읽는다(U6의 범위).
- 원격 Tasty 포트 발견도 exec 채널로 한다. 포트 발견은 tasty-network transport 안에서 일어나고 앱은 설정값만 준다.

### 5.3 내장 SSH SFTP

- Explorer는 SFTP로 읽는다.
- 뷰어는 U7, 쓰기와 파일 관리는 U8의 범위다.

### 5.4 원격 Tasty attach

- 범위(U2): 1단계는 원격 Tasty의 워크스페이스 목록과 상태다. 화면 attach는 2단계다.
- 경로(정본: tasty-network `identity.md` "토큰 전달", `transport.md` "채널 대응"·"요청 채널"):
  1. exec로 포트 발견. 원격의 연결 레코드(포트·토큰·인스턴스 ID)를 한 번에 읽는다. 발견기와 레코드 파서, 우선순위와 폴백 규칙은 tasty-network의 것을 그대로 쓴다(`tasty-net-ssh::discover_remote_port`). 앱은 데스크톱 Tasty의 관례대로 먼저 `tasty port --record`로 레코드 파일 `tasty.port.record-v2`를 찾고, 그 발견이 원격 인스턴스 없음이나 포트 해석 실패로 끝나면 숫자 포트 발견(`tasty port`, `tasty.port`)으로 한 번 더 연다. 숫자 포트만 오면(전환 전 Tasty) 연결은 `PeerTooOld`로 끝난다. 프로필이 포트 파일을 적었으면 그 경로를 레코드로 읽고 숫자 포트로 넘어가지 않는다. `PeerTooOld`로 끝난 연결은 앱이 다시 열지 않고, 사용자가 다시 연결할 때만 연다.
  2. 로컬 루프백 포워딩 종단으로 `direct-tcpip` 터널.
  3. 채널마다 handshake v2. 첫 메시지의 `purpose`가 `attach`·`bulk`·`request` 중 하나다. `attach`·`request`는 토큰과 기기 서명으로 인증한다. `bulk`는 토큰과 부모 attach 링크가 발급한 자격을 낸다. 요청 채널은 attach 링크 없이 혼자 열 수 있다.
- 토큰은 로그·UI에 내보내지 않는다.
- 원격 Tasty 기기 키 신뢰 저장소(`PeerKeyStore`)는 앱이 준다. 첫 등록은 `pin_if_absent` 한 번으로 원자적으로 정하고, 기록을 바꾸는 길은 사용자의 명시적 재등록 하나다. 키 바뀜은 앱에 `HandshakeFailure::PeerKeyMismatch { expected, got }`로 온다.
- 원격 쪽이 v2 연결 레코드를 게시하는 일은 tasty 몫이다. Android attach는 그 게시가 있는 tasty에만 붙는다.
- 메서드와 응답은 tasty가 정한다(R3). 요청 채널은 운반만 한다.
- 1단계 메서드(R3 A): 읽기 전용 원자 메서드 `workspace.overview`. 원격 Tasty는 요청 채널을 받아 이 메서드로 연결한다. 응답 타입은 `tasty-attach-protocol`이 공개하고, 앱은 그 타입으로 해석한다. params는 인자가 없고 앱은 `{}`를 보낸다.
- 경로 문법(R3 B): 원격 Tasty는 descriptor에 `path_syntax`(`posix`·`windows`)를 알린다. 앱은 원격 경로를 잇거나 부모를 구할 때 이 값을 쓰고, 경로 모양으로 OS를 추정하지 않는다.
- 미지원 메서드 코드: 원격 Tasty는 모르는 메서드에 JSON-RPC 오류 코드 `-32601`로 답한다. 값은 `tasty-attach-protocol`의 공개 상수 `METHOD_NOT_FOUND`다.
- 2단계에서 호스트의 워크스페이스 목록을 조회하는 동안에는 점유하지 않는다. 터미널을 선택하면 앱은 `holder=dialer`와 `target_workspace`로 연결한다. 점유 단위는 워크스페이스다. 미러와 이미 점유된 대상은 선택할 수 없다.
- 목록을 보낸 인스턴스와 연결 상대가 같고 첫 descriptor에 선택한 터미널이 있을 때 입력을 연다. 화면과 입력은 해당 터미널 하나에 연결한다. 다른 surface의 바이트는 표시하지 않는다. 점유가 풀리거나 선택한 터미널이 없어지거나 출력 유실을 통지받으면 연결을 닫는다.
- 대화형 SSH 터미널(U9)은 원격 Tasty 없이도 연다. 내장 SSH 백엔드의 셸과 PTY를 사용하고 탭을 다시 연결하면 새 셸을 연다.

### 5.5 연결 유지

- 앱이 앞에 있을 때만 연결을 유지한다(U5). tasty-network의 수명 설정 기본값을 그대로 쓴다(정본: tasty-network `docs/design/mobile.md` "수명 설정값"). 포그라운드 서비스는 두지 않는다.

## 6. CI와 고지

- 생성된 UniFFI Kotlin은 커밋하지 않는다. `app/build/` 아래에 생기고 `spotlessCheck`도 `**/build/**`를 빼고 본다.
- CI는 `v*` 태그 push와 손으로 돌릴 때만 돈다.
- 고지(U10): 고지 파일은 `scripts/notices.sh generate`가 레포 루트 `THIRD_PARTY_NOTICES.txt`로 만들고, 그 생성물을 커밋에 넣는다. 릴리스 워크플로는 `scripts/notices.sh check`로 다시 만들어 커밋된 파일과 비교한다. 고지 화면은 로고 메뉴 → About → Open source licenses로 열고, 고지 첫 항목은 앱 자신의 MIT(레포 루트 `LICENSE`)다.
