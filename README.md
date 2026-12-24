# DaniLiv

DaniLiv 1.0.0 transmite a tela de um app Android para até 3 pessoas, que assistem pelo navegador do celular ou do PC, sem instalar nada. O foco é privacidade: o modo principal compartilha **um único app**, e o **Não Perturbe** é ativado automaticamente durante a transmissão.

- Site / servidor: https://daniliv.onrender.com
- App: [Release v1.0.0](https://github.com/toryu-yudai/daniliv/releases/tag/v1.0.0) (`DaniLiv-1.0.0-arm64.apk`)

## Como usar

1. Instale o APK (Android 10 ou superior; o modo "um app" exige Android 14 ou superior).
2. Toque em **Iniciar transmissão**. No diálogo do Android, escolha **Compartilhar um aplicativo** (e não a tela inteira) e selecione o app.
3. Copie ou compartilhe o link `https://daniliv.onrender.com/v/<código>`. Quem receber abre no navegador.
4. Para esconder algo, use **Pausar (tela preta)**: quem assiste vê uma tela preta com "Transmissão pausada" e o áudio é silenciado. **Retomar** volta ao normal.
5. **Encerrar sala** encerra tudo e restaura o Não Perturbe como estava antes.

Sem PIN: o acesso é pelo link, com código aleatório seguro de 10 caracteres. **Gerar novo código** invalida o link anterior.

## Privacidade

- **Um app** (Android 14+): usa a captura de um único app do Android (`MediaProjectionConfig.createConfigForUserChoice()`). A escolha é feita no diálogo do sistema.
- **Não Perturbe**: se o acesso à política de notificações for concedido, o app ativa o Não Perturbe ao iniciar e restaura o estado anterior ao encerrar, inclusive em erro, revogação da captura ou fechamento do serviço. Se o acesso for negado, a transmissão funciona mesmo assim.
- Opcional: **botão flutuante** de pausa (permissão "sobrepor a outros apps"). Sem ele, Pausar/Retomar e Encerrar ficam na notificação persistente.
- Não usa serviço de acessibilidade e não bloqueia apps de mensagem.

## Áudio

Interruptores separados para **microfone** e **áudio interno do app** (Android 10+). Apps que bloqueiam a captura de áudio ficam mudos. Durante a pausa, os dois são silenciados.

## Rede (NAT)

O servidor entrega servidores STUN públicos (Google e Cloudflare). Não há TURN: conexões atrás de NAT simétrico, comum em algumas redes 4G/5G, podem não conectar. Um TURN pode ser configurado depois pelas variáveis `TURN_URLS`, `TURN_USERNAME` e `TURN_CREDENTIAL` do servidor.

## Desenvolvimento

Servidor e visualizador (`web/`, Node.js + `ws`):

```
cd web
npm ci
npm start      # porta PORT (padrão 10000)
npm test
```

Rotas: `/`, `/healthz`, `/api/ice`, `/v/<código>`, WebSocket de sinalização.

App Android (`android/`, Kotlin + Compose), igual ao padrão do PlumaNote:

```
cd android
./gradlew :app:assembleArm64Release :app:assembleX86_64Release
```

A assinatura usa `android/keystore.properties` (não versionado).

## Licença

MIT, ver `LICENSE`. Avisos de terceiros em `NOTICE.md`.

DaniLiv · feito por Tōryū
