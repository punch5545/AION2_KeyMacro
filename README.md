# AION2 KeyMacro

Shizuku 기반 키보드 입력 매크로 앱 (AION2, 안드로이드). **루팅 불필요, uinput/evdev 미사용.**
모든 입력 출력은 Shizuku(셸 권한)를 통한 `InputManager.injectInputEvent` 로만 나갑니다.

- 입력 **캡처**(트리거 감지) = AccessibilityService
- 입력 **출력**(게임으로 주입) = Shizuku

## 빌드

```bash
./gradlew assembleDebug
```

Android SDK (compileSdk 35, build-tools 35.0.0) 가 필요합니다. `local.properties` 의 `sdk.dir` 로 지정하세요.

## M1 게이트 — 실기기에서 먼저 확인할 것

이 앱 전체가 아래 한 줄에 달려 있습니다.

- [ ] Shizuku 를 활성화하고 앱에서 권한을 부여한다
- [ ] AION2 를 실행해 **키 설정(키 바인딩) 화면**을 연다
- [ ] 앱의 `KEYCODE_1 한 번 주입` 버튼을 누른다
- [ ] 게임이 하드웨어 키보드처럼 `1` 을 인식하는가?

**인식되지 않으면 여기서 중단입니다.** 주입되는 이벤트는 실제 입력 장치가 아닌 가상 키보드
(`deviceId = KeyCharacterMap.VIRTUAL_KEYBOARD` = -1)입니다. 게임이 실제 `InputDevice` 만
신뢰하도록 필터링한다면 루팅 없는 우회 방법은 존재하지 않습니다 (유일한 우회는 uinput = 루팅,
이 프로젝트에서는 금지). 자세한 내용은 `ShizukuInjector` 의 KDoc 을 보세요.

주입 자체의 성공/실패는 앱 화면의 로그와 `adb logcat -s ShizukuInjector` 로 확인할 수 있습니다.
"주입 성공" 은 시스템이 이벤트를 수락했다는 뜻이지, 게임이 그것을 읽었다는 뜻은 아닙니다.
