# RelatoPro

App Android (Kotlin + Jetpack Compose) para inspeções técnicas, checklists e relatórios em PDF.

## Atualizações do app

O app se atualiza pelo próprio celular, no mesmo modelo do app do CHECK-ON:

1. A cada envio para a branch `main`, o workflow **"Aplicativo RelatoPro"** (`.github/workflows/release.yml`) roda os testes, gera o APK assinado e publica em **Releases** (versão `1.0.N`).
2. No app, em **Configurações → Atualizações**, toque em **Verificar atualizações**. Se houver versão nova, ela é baixada na hora.
3. Toque em **Instalar agora**. A versão nova entra por cima da atual: relatórios, checklists e fotos continuam no celular. Na primeira vez, o Android pede para permitir instalar apps do RelatoPro.

O app não fica verificando sozinho: só procura quando você toca no botão.

### Configuração (uma vez)

**1. Chave de assinatura (no GitHub).** O Android só aceita a atualização se o APK novo tiver a mesma chave do app instalado. Se você instala o app pelo Android Studio, a chave é a de depuração do seu computador:

- Windows: `C:\Users\<seu usuário>\.android\debug.keystore`
- Mac/Linux: `~/.android/debug.keystore`

No GitHub, abra **Settings → Secrets and variables → Actions → New repository secret** e crie `RELATOPRO_KEYSTORE_BASE64` com o arquivo em base64. No PowerShell:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\.android\debug.keystore")) | Set-Clipboard
```

Isso copia o texto; cole no valor do segredo. Se usar outra chave (`.jks`), crie também `RELATOPRO_KEYSTORE_PASSWORD`, `RELATOPRO_KEY_ALIAS` e `RELATOPRO_KEY_PASSWORD`. Sem o segredo, o workflow só gera o APK de teste e não publica nada em Releases.

**2. Token de leitura (no celular).** O repositório é privado, então o app precisa de um token para ver as releases:

1. Em github.com, abra **Settings → Developer settings → Personal access tokens → Fine-grained tokens → Generate new token**.
2. Em **Repository access**, escolha **Only select repositories** → `relatopro`.
3. Em **Permissions → Repository permissions → Contents**, escolha **Read-only**.
4. Gere o token e cole no app, em **Configurações → Atualizações → Token do GitHub**.

## Compilar localmente

Abra a pasta no Android Studio, ou rode:

```bash
./gradlew testDebugUnitTest assembleDebug
```
