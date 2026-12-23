# 의존 규칙

`rust/Cargo.lock`에 잠그는 판을 정하는 규칙이다. git 의존의 rev를 올리는 절차는 [README](../../README.md)의 "Rust core"에 있다.

## 새 판 게시 2주 규칙

게시된 지 2주가 지난 판만 잠근다(2026-12-23 결정). 잘못 올라왔거나 악의로 올라온 판은 대개 그 안에 드러나 내려가기 때문이다. 설정 문서 라이브러리를 함께 쓰는 tasty-account도 같은 규칙을 쓴다. 기준이 같아야 두 레포의 lock을 맞추기 쉽다.

- 보는 것: `Cargo.lock`에 새로 잠그는 crates.io 판. 간접 의존도 본다. 게시일은 crates.io API의 `created_at`(UTC)이다. git 의존은 rev로 고정하므로 보지 않지만, git 의존이 새로 데려오는 crates.io 판은 본다.
- 재는 때: `Cargo.lock`을 바꾸는 커밋마다.
- 2주가 안 됐으면 요구 조건에 맞는 앞 판으로 낮춘다. 앞 판이 없으면 2주가 지날 때까지 기다린다.
- 예외: 보안 공지를 해결한 판은 기다리지 않고 잠근다. 커밋 메시지에 판, 게시일, 공지 ID를 적는다.

```bash
git diff rust/Cargo.lock          # 새로 잠근 판
curl -s -A 'dependency-check' https://crates.io/api/v1/crates/<이름>/<판> | python3 -c 'import json, sys; print(json.load(sys.stdin)["version"]["created_at"])'
cargo update -p <이름>@<판> --precise <앞 판>   # rust/에서, 낮출 때
```
