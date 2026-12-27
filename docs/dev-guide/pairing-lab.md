# QR 페어링 실험 (같은 LAN, debug 전용)

debug APK에는 **Tasty P2P Lab** 런처가 하나 더 있다. PC의 일회용 초대 QR을 읽어 승인을 받고, 같은 네트워크 안에서 P2P로 직접 연결해 데이터가 오가는지 확인하는 실험이다. 제품 기능이 아니며, 앱의 다른 화면에서 이리로 오는 길은 없다.

스캐너, 카메라 권한, 실험 화면, 런처, 화면 문구는 debug 빌드에만 있다(`app/src/debug`와 `debugImplementation`). 초대를 읽고 승인을 요청하고 연결을 여는 코드(`net/pairing/`)는 main 소스에 있지만 main의 다른 코드는 부르지 않는다. SSH 프로필과 일반 런처의 동작은 그대로다.

## 쓰는 순서

PC 쪽은 [tasty-network](https://github.com/tasty-terminal/tasty-network)의 `scripts/pairing-host.py`다. 쓰는 법은 그 레포의 `docs/examples.md`에 있다.

1. `./gradlew :app:assembleDebug`로 debug APK를 만들어 설치하고, PC에서 `pairing-host.py`를 띄운다.
2. **Tasty P2P Lab**을 열어 PC의 QR을 스캔하거나, 시스템 선택기로 QR 이미지를 연다. 이미지에는 일회용 자격이 들어 있으니 남에게 보이지 않고, 끝나면 사본을 지운다.
3. 화면의 PC ID 앞자리가 PC에 나온 것과 같은지 보고 페어링을 요청한다. API 37에서는 로컬 네트워크 권한을 묻는다. PC에 나온 휴대폰 ID 앞자리가 앱의 것과 같으면 PC에서 승인한다. 거절됐거나 만료된 초대는 다시 쓸 수 없으니 새 QR을 만든다.
4. 확인이 끝나면 다시 연결하는 버튼으로 QR 없이 한 번 더 확인할 수 있다. 이 기기에서 삭제해도 PC의 허용 목록은 그대로다.

스캐너 화면은 라이브러리(zxing-android-embedded)의 화면에 취소 버튼을 더한 것이다. 스캔하지 않고 나가려면 취소를 눌러 실험 화면으로 돌아온다.

## 초대 형식

실험용 임시 형식이다. `|`로 나눈 ASCII 아홉 필드이고 순서는 이렇다.

| 순서 | 필드 |
|---|---|
| 1 | `tasty-pair-v1` |
| 2 | PC의 사설 IPv4 주소 |
| 3 | rendezvous 서버의 UDP 포트 |
| 4 | 서버 공개키 |
| 5 | PC 기기 ID |
| 6 | 승인용 TCP 포트 |
| 7 | 만료 시각(Unix 초) |
| 8 | ticket(32바이트 난수, 소문자 16진수) |
| 9 | 초대마다 새로 만드는 TLS 인증서(DER의 URL-safe Base64) |

두 포트는 모두 PC가 연다. 앱은 TLS로 접속해 인증서가 초대의 것과 같은지와 IP 주소를 확인한 뒤 `pair-v1 <ticket> <휴대폰 기기 ID>` 한 줄을 보낸다. PC는 `Y`나 `N` 한 바이트로 답한다. 공용 인터넷은 필요 없다.

## 저장하는 것과 키 폴더

- 초대 원문과 ticket은 메모리에만 있다. 저장하지 않고 로그에 남기지 않는다. 화면은 캡처를 막고(`FLAG_SECURE`), 다른 앱이 보낸 인텐트로는 초대를 받지 않는다.
- echo까지 맞으면 PC의 주소, UDP 포트, 서버 공개키, 기기 ID만 백업하지 않는 폴더의 `pairing-lab-v1` 파일에 저장한다. PC는 하나만 기억한다. PC의 주소나 키가 바뀌면 새 초대가 필요하다.
- 휴대폰의 기기 ID는 앱의 것을 그대로 쓴다. 그래서 확인하는 동안 앱의 키 폴더(`net`) 위에 P2P를 켠 `TastyNet`을 하나 더 열고, 끝나면 닫는다. 앱은 프로세스마다 `TastyNet`을 하나만 여는 것이 원칙이고 이 실험만 예외다.
- 그때 키 폴더에 잠금 파일 `p2p.lock`이 생기고, 닫은 뒤에도 파일은 남는다. 앱의 신뢰 기록(`net/peers`)은 읽지도 쓰지도 않는다.

## 시험

- `PairingInviteTest`(단위 시험)는 초대를 읽는 규칙을 본다.
- `PairingLabTest`(기기 시험)는 PC 쪽 데모가 있어야 도는 선택 시험이다. 인자 `-e pairingLab yes`가 없으면 건너뛴다. 돌리려면 두 debug APK를 설치하고, 새 초대 PNG를 앱 폴더의 `cache/invitation.png`에 두고, API 37에서는 로컬 네트워크 권한을 준다. 시험은 이미지를 읽은 직후 지운다. 읽지 못해도 지운다.
- 에뮬레이터로 돌릴 때는 PC 쪽 데모를 다른 기기에서 띄운다. 에뮬레이터는 자기를 띄운 기기의 LAN 주소로 TCP를 열지 못한다. 부팅 직후 20초쯤은 네트워크가 아직 붙지 않아 승인 요청이 시간 초과로 끝나므로, 네트워크가 붙은 뒤에 시작한다.

## 의존과 고지

zxing은 debug APK에만 들어가고 배포하는 release APK에는 없어서 `notices/gradle-licenses.tsv`에 행을 두지 않는다. release 의존에 섞여 들어가면 `scripts/notices.sh check`가 행이 없다고 실패한다.
