# Tasty Android

Tasty의 Android 앱 소스 레포다. 공개 레포다.

## 역할

- 모바일은 데스크톱 Tasty와 다른 형태로 만든다. 데스크톱의 제품 원칙을 그대로 적용하지 않으며, 원칙은 따로 정한다.
- 플러그인 시스템을 지원하지 않는다. 공식 플러그인 기능은 앱에 내장한다. 데모용 플러그인은 제외한다.
- 본체 기능인 Explorer도 내장한다.
- 원격 파일은 SSH 연결로 가져온다. 파일은 SFTP로 읽고, Git 정보는 원격에서 `git` 명령을 실행해 읽는다. 이를 위해 본체에 전용 채널을 추가하지 않는다.
- 원격 환경이나 원격 Tasty에 필요한 플러그인·기능이 없으면 시각적 피드백만 보여 준다.
- Kotlin + Jetpack Compose로 만들고, 본체와 맞아야 하는 로직은 Rust 크레이트를 UniFFI로 공유한다.

## Git 규칙

- 커밋 형식과 단위는 [커밋 컨벤션](https://github.com/tasty-terminal/tasty/blob/develop/docs/dev-guide/commit-convention.md)을 따른다.
- 새 clone에서 `git config core.hooksPath .githooks`를 한 번 실행해 훅을 켠다. pre-commit은 그 clone의 로컬 설정 `tasty.localCheck`가 가리키는 검사가 있으면 실행하고, 없으면 아무것도 하지 않는다.
- `--no-verify`를 쓰지 않는다. 훅이 막으면 우회하지 말고 고치거나 보고한다.
- `.claude`와 `.claude-workspace`는 git에 넣지 않는다. 로컬 경로와 로컬 작업 문서를 이 레포에 적지 않는다.
