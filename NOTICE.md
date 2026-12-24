# Avisos de terceiros — DaniLiv

O DaniLiv é distribuído sob a licença **MIT** (ver `LICENSE`). Ele usa as peças abaixo. Nenhuma é GPL.

## App Android

- **stream-webrtc-android 1.2.2** — https://github.com/GetStream/webrtc-android — **Apache License 2.0**.
  Empacota o WebRTC do Google (https://webrtc.org, **BSD 3-Clause**, Copyright The WebRTC project authors).
  A versão 1.2.2 foi escolhida porque é a última em que o gancho `AudioRecordDataCallback` é chamado
  antes de o áudio ir para o codificador; é por ele que o DaniLiv mistura o áudio interno do app e
  silencia o áudio durante a pausa.
- **OkHttp / Okio** — https://square.github.io/okhttp/ — **Apache License 2.0**.
- **AndroidX (Core, Activity, Lifecycle) e Jetpack Compose** — https://developer.android.com/jetpack — **Apache License 2.0**.
- **Kotlin e kotlinx.coroutines** — https://kotlinlang.org — **Apache License 2.0**.

## Servidor e visualizador web

- **ws** — https://github.com/websockets/ws — **MIT**.
- **Node.js** — https://nodejs.org — **MIT**.
