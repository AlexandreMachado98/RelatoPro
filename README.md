# RelatoPro

App Android (Kotlin + Jetpack Compose) para inspeções técnicas, checklists e relatórios em PDF.

## Atualizações do app

O app se atualiza pelo próprio celular, no mesmo modelo do app do CHECK-ON:

1. A cada envio para a branch `main`, o workflow **"Aplicativo RelatoPro"** (`.github/workflows/release.yml`) roda os testes, gera o APK assinado e publica em **Releases** (versão `1.0.N`).
2. Com o app aberto, ele procura versão nova sozinho (ao abrir e depois a cada 30 minutos). Quando acha, baixa e instala por cima da atual: relatórios, checklists e fotos continuam no celular.
3. Na primeira vez, o Android pede para permitir que o RelatoPro instale apps; depois disso, as próximas versões entram sozinhas. Em Android 11 ou mais antigo, o Android ainda mostra uma confirmação a cada atualização.

Para procurar na hora, use **Configurações → Atualizações → Verificar atualizações**.

### Configuração (uma vez): chave de assinatura no GitHub

O Android só aceita a atualização se o APK novo tiver a mesma chave do app instalado. Se você instala o app pelo Android Studio, a chave é a de depuração do seu computador:

- Windows: `C:\Users\<seu usuário>\.android\debug.keystore`
- Mac/Linux: `~/.android/debug.keystore`

No GitHub, abra **Settings → Secrets and variables → Actions → New repository secret** e crie `RELATOPRO_KEYSTORE_BASE64` com o arquivo em base64. No PowerShell:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\.android\debug.keystore")) | Set-Clipboard
```

Isso copia o texto; cole no valor do segredo. Se usar outra chave (`.jks`), crie também `RELATOPRO_KEYSTORE_PASSWORD`, `RELATOPRO_KEY_ALIAS` e `RELATOPRO_KEY_PASSWORD`. Sem o segredo, o workflow só gera o APK de teste e não publica nada em Releases.

O app consulta as versões novas sem login, porque o repositório é público. Se um dia o repositório virar privado, o botão de atualização para de funcionar.

## Compilar localmente

Abra a pasta no Android Studio, ou rode:

```bash
./gradlew testDebugUnitTest assembleDebug
```
