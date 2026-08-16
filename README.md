# AION2 KeyMacro

Shizuku 기반 키보드 입력 매크로 앱 (AION2, 안드로이드). **루팅 불필요, uinput/evdev 미사용.**
모든 입력 출력은 Shizuku(셸 권한)를 통한 `InputManager.injectInputEvent` 로만 나갑니다.

- 입력 **캡처**(트리거 감지) = AccessibilityService
- 입력 **출력**(게임으로 주입) = Shizuku

터치 좌표 주입·제스처(`dispatchGesture`)는 사용하지 않으므로, 게임 터치와 충돌하는 문제가 원천적으로 없습니다.
자동 사냥·자동 타겟팅·조건 분기·화면 인식은 **구현되어 있지 않습니다**. 이 앱은 입력 보조 매크로입니다.

## 빌드

```bash
./gradlew assembleDebug        # APK
./gradlew testDebugUnitTest    # 엔진 단위 테스트 (20개)
```

Android SDK (compileSdk 35, build-tools 35.0.0) 가 필요하며 `local.properties` 의 `sdk.dir` 로 지정합니다.
minSdk 26 / targetSdk 35, Kotlin + 클래식 View(XML).

## 사용 준비

1. **Shizuku** 설치 후 활성화 (무선 디버깅 또는 PC adb). 재부팅할 때마다 다시 활성화해야 합니다.
2. 앱에서 **Shizuku 권한 요청** → 허용.
3. **접근성 설정**에서 `AION2 KeyMacro` 서비스 켜기 (볼륨 키 캡처와 오버레이용).
4. 대시보드의 **매크로 사용** 스위치 켜기 (1·3이 모두 준비돼야 켜집니다).

긴급 정지: **트리거 반대쪽 볼륨 키를 빠르게 두 번**. 화면이 꺼져도 즉시 정지합니다.

## 구조

```
app.aion2keymacro/
  MainActivity.kt                 대시보드 + 매크로 편집기 (같은 액티비티의 두 패널)
  StepAdapter.kt                  단계 목록 (드래그 재정렬)
  inject/
    KeyInjector.kt                주입 추상화 (엔진을 JVM 단위 테스트 가능하게 유지)
    ShizukuInjector.kt            IInputManager.injectInputEvent 래퍼
    KeyInjectionEngine.kt         시퀀스 실행 상태 머신, heldKeys 추적, 안전 정지
    MacroRuntime.kt               프로세스 전역 엔진 소유자 + 모든 정지 경로의 수렴점
  trigger/
    TriggerAccessibilityService.kt  볼륨 키 필터(캡처 전용) + 오버레이 소유
    FloatingTriggerOverlay.kt       플로팅 트리거 버튼
    StatusIndicatorOverlay.kt       실행 상태 표시
  data/
    Macro.kt / MacroStore.kt / Keymap.kt
```

## 실기기 확인 체크리스트

에뮬레이터로는 Shizuku·게임 동작을 확인할 수 없습니다. 아래는 반드시 실기기(Galaxy, Android 13+)에서 확인해야 합니다.

### M1 게이트 — 이것이 실패하면 프로젝트는 여기서 중단입니다

- [ ] Shizuku 활성화 + 앱 권한 허용 → 대시보드에 "Shizuku 연결됨" 표시
- [ ] `KEYCODE_1 한 번 주입` 버튼 → 로그에 "주입 성공"
- [ ] AION2 **키 설정(키 바인딩) 화면**을 연 상태에서 같은 버튼 → 게임이 하드웨어 키보드처럼 `1` 로 인식하는가?

**인식되지 않으면 우회 방법이 없습니다.** 주입되는 이벤트는 실제 입력 장치가 아닌 가상 키보드
(`deviceId = KeyCharacterMap.VIRTUAL_KEYBOARD` = -1)입니다. 게임이 실제 `InputDevice` 만 신뢰하도록
필터링한다면 유일한 우회는 uinput(= 루팅)이며 이 프로젝트에서는 금지되어 있습니다.
자세한 내용은 `ShizukuInjector` 의 KDoc 을 보세요.

"주입 성공" 은 시스템이 이벤트를 수락했다는 뜻이지, 게임이 그것을 읽었다는 뜻이 아닙니다.
`adb logcat -s ShizukuInjector` 로 실제 사용된 injectInputEvent 오버로드와 실패 원인을 확인할 수 있습니다.

### 그 외 확인 항목

- [ ] 볼륨 하 길게 누름 → 시퀀스가 반복 주입되고, 떼면 현재 단계까지 마치고 정지
- [ ] 누르는 동안 **볼륨 크기가 변하지 않음** (One UI 미디어 볼륨 패널이 먼저 뜨지 않는지 확인 —
      뜬다면 `adb logcat -s TriggerAccessibility` 에 onKeyEvent 가 찍히는지부터 보세요)
- [ ] 매크로 사용 OFF 상태에서는 볼륨 키가 정상 동작
- [ ] 정지·연결 끊김·예외 어느 경로로도 눌린 채 남는 키가 없음 (캐릭터가 굳거나 스킬이 물리지 않음)
- [ ] 긴급 정지(반대쪽 볼륨 키 두 번) 동작
- [ ] Shizuku 를 끄면 매크로가 즉시 멈추고 스위치가 비활성화되며 안내가 표시됨
- [ ] 앱 재시작 후에도 매크로/설정이 유지됨
- [ ] 플로팅 버튼 트리거: 본체를 누르면 시작, 떼면 정지. 손잡이(≡)를 끌면 위치 이동
- [ ] 캐릭터별로 `holdMs` / `delayMs` 튜닝 (스킬 시전 속도가 캐릭터마다 다릅니다)

## 제약 사항

1. **주입 이벤트 필터링 (하드 바운더리)** — 위 M1 게이트 참조. 게임이 가상 deviceId 를 무시하면
   루팅 없는 우회는 없습니다. 최우선 확인 항목입니다.
2. **Shizuku 의존** — 미실행/권한 없음/재부팅 후 미활성화 시 동작하지 않습니다. 연결이 끊기면
   즉시 정지하고 눌린 키를 모두 뗍니다.
3. **숨김 API 버전 민감성** — `injectInputEvent` 시그니처는 API 레벨마다 다릅니다. 이 앱은
   기기의 실제 `IInputManager` 를 리플렉션으로 조회하고 오버로드를 런타임에 탐색합니다
   (2인자 `injectInputEvent`, 실패 시 API 34+ 의 3인자 `injectInputEventToTarget`).
4. **볼륨 키 필터** — One UI 미디어 볼륨보다 먼저 잡히는지 실기기 확인이 필요합니다.
5. **사용 책임** — 입력 보조 목적에 한정되며, 사용에 대한 책임은 사용자에게 있습니다.
