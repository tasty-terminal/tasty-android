# 릴리스 절차

## 원칙

- 릴리스는 `main`의 커밋에 붙인 **Git 태그 push**로 트리거된다(`.github/workflows/release.yml`). 태그 이름은 `v<versionName>`이다(예: `v0.1.0`).
- 브랜치는 `develop`·`release`·`main` 세 가지다. 작업은 `develop`에 쌓이고, 릴리스 후보는 `release`에서 다듬고, `main`은 릴리스한 커밋만 가진다.
- 릴리스 때만 문제가 되는 검사(고지 파일, 보안 권고, release 변형 빌드, 판 번호)는 태그 push로 도는 `release.yml`에 있다. 나머지 검사는 `ci.yml`에 있고, `ci.yml`도 `v*` 태그 push와 손으로 돌릴 때만 돈다. 브랜치 push와 pull request에서는 GitHub 검사가 돌지 않으므로, 개발 중에는 debug 프로필로 로컬에서 검사한다(사용자 결정 2026-12-27).
- release APK는 `release.yml`이 CI에서 서명하고, 배포는 그 태그의 GitHub Release에 APK를 첨부하는 것뿐이다(아래 "서명과 배포").

## 버전 정책

판은 `app/build.gradle.kts`의 `defaultConfig`에 있는 두 값이다.

- `versionName`: `MAJOR.MINOR.PATCH`, 시험판은 `MAJOR.MINOR.PATCH-alpha.N`(예: `0.1.0-alpha.1`, N은 1부터). 태그 이름(`v` 뒤)과 같아야 한다. `-`가 있는 판은 GitHub에 Pre-release로 올라가고 최신 릴리스로 표시되지 않는다. 시험판 뒤의 정식판은 접미사를 뗀 같은 판이다(`0.1.0-alpha.2` 다음 `0.1.0`).
- `versionCode`: 정수. 릴리스마다 앞 릴리스보다 크게 올린다. 시험판도 한 번씩 센다. 같거나 작으면 앞 판 위에 설치되지 않는다.

앱 id: `applicationId`와 `namespace`는 둘 다 `io.github.tasty_terminal.tasty`다(사용자 결정 2026-12-10). 데스크톱 macOS 번들 id `io.github.tasty-terminal.tasty`와 같은 계열이고, Android id에는 하이픈을 쓸 수 없어 `tasty_terminal`로 적는다. 배포 뒤에는 `applicationId`를 바꿀 수 없다. 바꾸면 다른 앱이 되어 이미 설치한 앱이 업데이트를 받지 못한다. `namespace`와 Kotlin 소스 패키지 `dev.tasty.android`는 내부 이름이라 배포 뒤에도 바꿀 수 있다.

두 값은 `release` 브랜치에서 한 커밋으로 올린다(`build: raise the version to X.Y.Z`). `develop`은 역병합으로 따라간다. patch는 릴리스할 때 올리고, minor·major는 사용자가 정한다. 자체 검증용 빌드는 판을 올리지 않는다.

## 검사가 도는 때

| 워크플로·잡 | 도는 때 | 보는 것 |
|---|---|---|
| `ci.yml` `build` | `v*` 태그 push, 손으로 돌릴 때(workflow_dispatch) | 개발 중에 로컬에서 debug 프로필로 잡아야 하는 문제를 다시 본다: 번역 폴더·키, Rust 포맷·Clippy(호스트·Android)·시험, 모바일 금지 의존, `cargo deny` 라이선스·금지 크레이트·출처, Gradle wrapper, Kotlin 포맷, Lint, 단위 시험, debug APK. 아이콘 출처 표(`scripts/notices.sh icons`)는 손으로 돌릴 때만 보고, 태그 push에서는 `release.yml`의 고지 검사(`scripts/notices.sh check`)가 본다 |
| `release.yml` `verify-version` | `v*` 태그 push, 손으로 돌릴 때(workflow_dispatch) | 태그 커밋이 `main`에 있는지, 태그와 `versionName`이 같은지(이 둘은 태그 push 때만), `versionCode`가 `main` 이력에 있는 앞 `v*` 태그보다 큰지(태그 push 때는 그 태그 자신을 뺀다) |
| `release.yml` `release-checks` | `verify-version`이 통과한 뒤 | 아래 표 |
| `release.yml` `github-release` | `v*` 태그 push 때 `release-checks`가 통과한 뒤 | 검사가 아니라 배포다. 그 태그의 GitHub Release를 만든다(아래 "서명과 배포") |

`release-checks`의 단계와 각 단계가 잡는 것:

| 단계 | 잡는 것 |
|---|---|
| cargo deny (advisories) | 앱에 들어가는 Rust 의존에 알려진 보안 권고가 있는 것. 권고는 코드와 상관없이 나오므로 `ci.yml`에서는 보지 않는다(`rust/deny.toml` 머리말) |
| License notice is up to date | 커밋된 `THIRD_PARTY_NOTICES.txt`가 지금 의존·원문 파일·아이콘으로 다시 만든 고지와 다른 것. 라이선스 목록 일치, 원문 없는 크레이트 목록, 원문 판(Rust 표준 라이브러리·JNA)도 여기서 본다(`scripts/notices.sh check`) |
| Build and lint the release APK | release 변형만의 컴파일 실패와 release Lint 오류(`assembleRelease lintRelease`, 서명 없음) |
| License notice in the release APK is the committed file | release APK 안 `assets/THIRD_PARTY_NOTICES.txt`가 커밋된 고지 파일과 다른 것 |
| Sign the release APK | 서명 비밀값이 없거나 틀린 것(키 파일이 깨졌거나, 암호·alias가 키와 맞지 않는 것). 서명한 APK를 `apksigner verify --print-certs`로 확인한다 |

각 단계의 정확한 조건은 워크플로의 그 단계와 `scripts/notices.sh`가 정본이다.

## 릴리스 단계

### 1. release 올리기

`release`를 `develop`에서 고른 커밋으로 올리고 push한다.

```bash
git fetch origin
git switch release
git merge --ff-only origin/release
git merge <develop에서 고른 커밋>
git push origin release
```

### 2. 판 올리기

`release`에서 `versionName`과 `versionCode`를 올려 커밋하고 push한다(위 "버전 정책"). 손으로 돌리는 `release.yml`도 `versionCode`를 앞 태그와 비교하므로 3보다 먼저 한다.

### 3. 릴리스 검사를 미리 돌리기

태그를 찍기 전에 Actions → Release → Run workflow에서 `release`를 고르거나 `gh workflow run release.yml --ref release`로 `release.yml`을 돌린다. 태그가 없으므로 태그 확인 두 단계와 GitHub Release 만들기는 건너뛰고 나머지는 서명까지 태그 push 때와 같다. `gh workflow run ci.yml --ref release`로 `ci.yml`도 같은 커밋에서 돌린다. 둘 중 하나라도 실패하면 `release`에서 고쳐 커밋하고 push한 뒤 다시 돌린다. 4의 태그는 두 실행이 모두 통과한 커밋에 찍는다. 그 뒤 `release`에 커밋을 더했으면 다시 돌려 통과한 커밋에 찍는다.

- 고지가 낡았으면 `scripts/notices.sh generate`로 다시 만들어 커밋한다. 원문 없는 크레이트나 낡은 원문 판 때문에 실패하면 `notices/`의 그 파일을 고친 뒤 다시 만든다.
- 보안 권고가 걸리면 그 의존을 고친 판으로 올린다. 올릴 판이 없으면 릴리스를 멈추고 어떻게 할지 정한다.
- 의존을 올릴 때는 새로 잠그는 판의 게시일을 확인한다([의존 규칙](dependencies.md)).
- release 빌드·Lint 오류는 원인을 고친다.
- 서명 단계가 비밀값이 없다고 실패하면 아래 "서명과 배포"의 키 등록을 한다. 키 파일·암호·alias가 맞지 않아 실패하면 오프라인 사본과 등록한 비밀값을 맞춘다.

로컬에서 같은 검사를 돌릴 때는 `rust/`에서 `cargo deny --locked --manifest-path tasty-mobile-core/Cargo.toml --config deny.toml check advisories`, 레포 루트에서 `scripts/notices.sh check`와 `./gradlew assembleRelease lintRelease`를 돌린다.

### 4. 태그 + push

`main`을 `release`로 fast-forward하고 3에서 통과한 `release`의 끝 커밋에 태그를 붙여 `release`·`main`과 태그를 한 번에 push한다. `--atomic`이라 하나라도 거부되면 아무것도 갱신되지 않는다.

```bash
git switch main
git merge --ff-only origin/main
git merge --ff-only release
git tag vX.Y.Z          # 'v' 접두사 + versionName과 정확히 같게
git push --atomic origin release main vX.Y.Z
```

태그 push가 `release.yml`과 `ci.yml`을 따로 시작한다. `github-release`는 `ci.yml`의 결과를 기다리지 않으므로, `ci.yml`의 검사를 릴리스 전에 보는 방법은 3에서 미리 통과시키는 것이다. `release.yml`의 `verify-version`은 태그 커밋이 `origin/main`의 조상이 아니거나, 태그와 `versionName`이 다르거나, `versionCode`가 `main` 이력에 있는 앞 `v*` 태그보다 크지 않으면 실패한다. 검사가 통과하면 `release-checks`가 APK에 서명하고, `github-release`가 그 태그로 GitHub Release를 만들어 서명한 APK(`tasty-android-vX.Y.Z.apk`)와 `THIRD_PARTY_NOTICES.txt`를 첨부한다. 릴리스 노트는 GitHub가 앞 태그 이후의 변경으로 만든다(`--generate-notes`). 실행 결과는 `gh run list --workflow=release.yml --limit 1`이나 `gh run watch <run-id>`로 본다.

`versionCode` 확인은 `main` 이력에 있는 `v*` 태그만 비교에 쓴다. `main`에 없어 거부된 태그는 남아도 비교에 들지 않고, `main`에 있는 채 실패한 태그를 남기면 다음 태그는 그 태그보다 `versionCode`를 올려야 한다. 태그 push 전에 3의 통과를 강제하는 GitHub 설정은 없다.

### 5. develop에 역병합

`release`(이때 `main`과 같은 커밋)를 `develop`에 합쳐 판 커밋과 릴리스 중 고친 것을 `develop`에 넣는다.

```bash
git switch develop
git merge --ff-only origin/develop
git merge release
git push origin develop
```

## 서명과 배포

- **배포처**: GitHub Release뿐이다. 태그 push로 도는 `release.yml`의 `github-release`가 그 태그의 Release를 만들고 서명한 APK와 고지 파일을 첨부한다. 스토어 업로드는 하지 않는다.
- **서명**: CI가 자동으로 한다. `release-checks`의 "Sign the release APK" 단계가 서명 없는 release APK를 Android SDK build-tools의 `zipalign`으로 정렬하고 `apksigner`로 서명한 뒤 `apksigner verify --print-certs`로 확인한다. 서명 체계는 apksigner 기본값대로 앱의 minSdk에 필요한 것만 넣는다(minSdk가 28 이상이면 v3 서명 하나). Gradle의 `signingConfig`는 쓰지 않는다. 이 단계는 손으로 돌릴 때도 돌므로 3의 미리 검사가 비밀값을 확인한다.
- **키**: PKCS12 keystore 하나다. 저장소 관리자가 한 번 만들어 GitHub Actions 비밀값으로 등록하고, 원본은 오프라인에 보관한다.

`release.yml`이 읽는 저장소 비밀값:

| 비밀값 | 뜻 |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | PKCS12 keystore 파일을 base64로 바꾼 것(줄바꿈 없이) |
| `ANDROID_KEYSTORE_PASSWORD` | keystore 암호 |
| `ANDROID_KEY_ALIAS` | keystore 안 서명 키의 alias |
| `ANDROID_KEY_PASSWORD` | 서명 키의 암호. PKCS12에서는 keystore 암호와 같다 |

하나라도 없으면 서명 단계가 없는 비밀값 이름을 적은 오류로 실패하고, 태그 push면 Release도 만들지 않는다. 암호는 환경 변수로만 넘기고(`apksigner`의 `env:` 방식) 명령줄에 쓰지 않는다. 키 파일은 러너 임시 폴더에 풀었다가 단계가 끝나면 지운다.

**키를 잃으면 이미 설치된 앱 위에 같은 앱으로 업데이트할 수 없다.** Android는 같은 키로 서명한 APK만 업데이트로 받는다. 그래서 keystore 파일과 암호의 오프라인 사본을 반드시 둔다. GitHub 비밀값은 다시 읽을 수 없으므로 사본이 될 수 없다.

### 키 만들기와 등록 (저장소 관리자, 한 번)

keytool은 JDK에 들어 있다. 암호는 명령줄에 쓰지 않고 프롬프트에 입력한다. PKCS12는 키 암호를 keystore 암호와 같게 둔다.

```bash
keytool -genkeypair -storetype PKCS12 -keystore tasty-android-release.p12 \
  -alias tasty-release-signing -keyalg RSA -keysize 4096 -validity 10000 \
  -dname "CN=Tasty Android"
```

keystore 파일과 암호를 오프라인에 보관한 뒤, base64로 바꿔 네 비밀값을 등록한다. 값을 명령줄에 쓰지 않도록 파일은 표준 입력으로 넘기고, 암호는 `gh`의 프롬프트에 붙여 넣는다.

```bash
base64 -w0 tasty-android-release.p12 > release-key.b64        # macOS: base64 -i tasty-android-release.p12 -o release-key.b64
gh secret set ANDROID_KEYSTORE_BASE64 -R tasty-terminal/tasty-android < release-key.b64
gh secret set ANDROID_KEYSTORE_PASSWORD -R tasty-terminal/tasty-android
gh secret set ANDROID_KEY_ALIAS -R tasty-terminal/tasty-android
gh secret set ANDROID_KEY_PASSWORD -R tasty-terminal/tasty-android
gh secret list -R tasty-terminal/tasty-android
rm release-key.b64
```

등록한 뒤 3처럼 `release.yml`을 손으로 돌려 "Sign the release APK" 단계가 통과하는지 본다.
