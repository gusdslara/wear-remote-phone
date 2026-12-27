# Wear Remote Phone — controle o celular pelo Galaxy Watch

> Antes chamado Pulso Remote e WearPhone. O `applicationId` e os ids internos continuam `wearphone`, para a
> atualização automática e o pareamento de quem já usa não quebrarem.

Dois apps com o mesmo `applicationId` (`com.gusdslara.wearphone`) e a mesma chave de assinatura (exigência do Wear Data Layer):

| Módulo | Onde roda | O que faz |
|--------|-----------|-----------|
| `wear` | Galaxy Watch (Wear OS) | Mostra a tela do celular, encaminha toques/arrastos, zoom por pinça ou bezel, tela cheia no círculo, escrita com teclado e voz, launcher de apps, teclado de PIN e ações |
| `phone` | Celular Android | "Ponte": um **serviço de acessibilidade** que captura a tela, executa os comandos e mantém a ponte com o relay E2EE |
| `core` | os dois | Protocolo, framing, cliente WebSocket RFC 6455, handshake HMAC e criptografia AES‑256‑GCM |
| `relay` | Servidor / VPS (opcional) | Relay WebSocket zero-knowledge em Node.js 24+ para acesso remoto fora do Wi‑Fi |

## Instalar (uma vez)

Baixe `wear-remote-phone-<versão>.apk` e `wear-remote-phone-watch-<versão>.apk` na página de
[Releases](https://github.com/gusdslara/wear-remote-phone/releases) (ou em [apps.gustavolara.pro](https://apps.gustavolara.pro)), ou compile:

```bash
./gradlew assembleRelease          # Windows: gradlew.bat assembleRelease
adb -s <CELULAR> install -r phone/build/outputs/apk/release/phone-release.apk
adb -s <RELOGIO> install -r wear/build/outputs/apk/release/wear-release.apk
```

No celular: abra **Wear Remote Phone** e toque em **Ativar em Acessibilidade**. Isso abre Acessibilidade › Apps instalados › Wear Remote Phone.
Instalando por `adb` não aparece "configuração restrita". Por arquivo APK pode aparecer; nesse caso use Info do app › menu de três pontos › Permitir configurações restritas.

Pronto. No relógio, abra **Wear Remote Phone**: ele conecta sozinho (modo **Automático** por padrão).

## Conexão

- **Automático** (padrão):
  - Se o celular estiver próximo via Bluetooth: tenta **Wi‑Fi LAN** (prazo curto) → **Bluetooth** → **Remoto (relay E2EE)**.
  - Se o celular estiver longe (sem nó próximo): tenta **Wi‑Fi LAN** → vai direto para **Remoto (relay E2EE)**.
- **Wi‑Fi LAN**: TCP direto na porta `47800`. O celular publica IP, porta e um segredo de 256 bits pelo Data Layer. Usa handshake HMAC mútuo e AES‑256‑GCM em cada pacote.
- **Bluetooth**: canal do Wear Data Layer (`ChannelClient`). Funciona quando o relógio está pareado por perto, com criptografia do próprio Wear OS.
- **Remoto**: conexão pela internet (LTE do relógio ou qualquer Wi‑Fi) usando WebSocket + criptografia ponta a ponta (veja abaixo). Precisa da senha do servidor, digitada uma vez no celular.

Se a conexão cair ou não abrir, o relógio tenta de novo sozinho enquanto o app estiver aberto. Um par que some
sem avisar é percebido em até 12 s no relógio e 16 s no celular.

Troque no menu da borda direita › Ajustes.

## Acesso remoto fora da LAN (Relay E2EE)

Quando o relógio está longe do celular (por exemplo, o relógio no Wi‑Fi do trabalho ou LTE e o celular em casa no 4G/Wi‑Fi), o **Wear Remote Phone** usa um relay WebSocket zero-knowledge:

- **Criptografia ponta a ponta (E2EE)**: o segredo de 256 bits gerado no celular é enviado ao relógio via Data Layer e salvo em cache local (`WearPrefs`) no primeiro pareamento perto do celular — assim o relógio continua conectando mesmo completamente longe do alcance Bluetooth.
- **Sala anônima**: o identificador da sala (`room`) é derivado com `SHA-256("wearphone-room:" || secret)` — o relay nunca vê o segredo nem a chave de sessão.
- **Senha obrigatória**: o servidor só aceita quem manda a senha, no cabeçalho `Authorization` (nunca na URL). Ela não vem no app nem está no repositório: digite em **Acesso de longe** no celular, e o relógio a recebe pelo Data Layer quando está perto.
- **Um relógio por vez**: outro relógio com a mesma chave recebe "Outro relógio está usando o celular" em vez de derrubar quem está em uso. O mesmo relógio, ao trocar de rede, retoma o lugar na hora.
- **Celular parado**: o Android corta a rede de apps em segundo plano no modo Soneca. Toque em **Permitir com o celular parado** para o relógio alcançar o celular também nessa hora.
- **Autenticação e sigilo**: mesmo sobre `ws://` ou por um servidor compartilhado, todo o tráfego passa pelo handshake mútuo HMAC-SHA256 (`Handshake`) e pacotes cifrados em AES‑256‑GCM (`SecureLink`).
- **Desconectar o relógio**: no celular, **Desconectar relógio**; no relógio, Ajustes › **Desconectar**. O celular troca a chave, derruba as conexões e recusa Wi‑Fi, Bluetooth e relay até alguém tocar em **Permitir de novo** nele. Pelo relógio sem conexão, só a chave do relógio é apagada: desconecte também no celular.
- **Configuração no celular**: em **Acesso de longe**, você liga ou desliga, digita a senha e vê a situação (pronto, falta a senha, senha errada, servidor fora do ar). Em **Avançado**, informe o endereço da sua própria instância; o padrão é `wss://projetos.gustavolara.pro/wearphone/ws`.

### Self-hosting do relay

Você pode hospedar o relay por conta própria usando o diretório [`relay/`](relay/README.md) (Node.js 24+, Docker Compose + Caddy). Ele não inicia sem senha. Passo a passo em [`relay/README.md`](relay/README.md).

## Uso no relógio

### Ver

| Modo | O que mostra |
|------|--------------|
| **Tela inteira** | O celular todo, cabendo dentro do círculo |
| **Preencher** | O círculo do relógio todo ocupado pela tela do celular. O zoom é calculado pelo formato de cada um, e dá para arrastar até os quatro cantos |
| **Zoom livre** | Qualquer ampliação até 9×, com minimapa e nível de zoom enquanto a imagem se move |

Nenhum botão fica por cima da imagem: todo toque nela é do celular, até na parte de baixo. Troque de modo no menu da borda
direita. O modo escolhido fica salvo.

### Usar

| Gesto | Efeito |
|-------|--------|
| Toque | toque no celular |
| Tocar e segurar | toque longo |
| Arrastar, na tela inteira | rola o celular |
| Arrastar, com zoom | move a imagem. **Arrastar**, no menu da direita, troca para rolar o celular |
| **Pinça** | zoom em volta dos dedos. Dois dedos também movem a imagem e nunca viram toque no celular |
| **Girar o bezel ou a coroa** | zoom. Sem bezel, use os botões de mais e menos do menu da direita |
| **Arrastar da borda esquerda para dentro** | menu do celular |
| **Arrastar da borda direita para dentro** | menu do relógio |

O gesto de menu precisa nascer na borda física, na altura do meio, e ir para dentro. Toque, toque longo e arrasto vertical
na borda continuam sendo do celular. Um traço curto em cada borda marca o lugar.

- **Menu do celular** (esquerda): Voltar no centro; em volta, Início, Recentes, Apps, Notificações, Atalhos rápidos, volume,
  Bloquear, captura de tela, modo fluido, menu de energia e Sair do app.
- **Menu do relógio** (direita): Escrever no centro, ou Desbloquear com o celular bloqueado; em volta, zoom, Preencher ou
  Tela inteira, Arrastar (com zoom), Ajustes e Sair do app.

Para fechar um menu: arraste para o lado, toque fora dele ou use o botão voltar. Na tela inteira, os ícones ao lado da
imagem abrem os mesmos menus com um toque, e o da direita vira **Escrever** com um campo em foco ou **Desbloquear** com o
celular bloqueado. Com TalkBack, os dois menus são botões na tela e ações da imagem.

Sem conexão, arrastar da borda esquerda sai do app. Depois de uma queda, o toque só volta a valer quando chega uma imagem
nova.

### Escrever

A tela **Escrever** mostra o texto que já está no campo do celular, com o cursor.

- **Teclado** abre o teclado do relógio com o texto atual, para corrigir em vez de redigitar.
- **Ditar** usa o reconhecimento de voz do relógio. Sem ele, abre a entrada de texto do sistema.
- **Apagar** tira um caractere; segurando, apaga palavras.
- Toque no texto ou gire o bezel para mover o cursor. O que você digita ou dita entra ali.
- Rolando: Concluir, Espaço, Apagar palavra, Limpar (com desfazer por 5 s), Enter e respostas rápidas.

O teclado e o ditado ficam presos ao campo em que abriram. Se o foco for para outro campo, nada é escrito nele: o teclado
fecha com um aviso e o texto fica guardado para inserir onde você quiser (senha não fica guardada). O mesmo vale se o campo
recusar a edição.

**Campos de senha**: o celular nunca manda o conteúdo como texto nem o registra em log. O relógio mostra só "Campo protegido", e o que
você digitar substitui tudo. Tocar em "mostrar senha" no celular não muda isso: o campo segue protegido enquanto a janela existir.
Dois limites: a imagem espelhada mostra o que a tela do celular mostra, inclusive uma senha revelada; e uma página web que troca o
campo e os elementos ao lado dele ao revelar a senha, sem rótulo de senha, pode escapar dessa proteção.

**PIN ou senha**: ao abrir, o celular acorda, mostra a tela de bloqueio e diz ao relógio se ela pede PIN ou senha. PIN vai pelo teclado numérico do relógio; senha, pelo teclado do sistema em modo senha (é preciso ter um teclado instalado no relógio). Dá para trocar entre os dois à mão.

O celular apaga o que já estava digitado, confere quantos caracteres entraram e só então confirma. Sem a conta certa, recomeça sem confirmar. Um PIN ou senha recusado nunca é tentado de novo sozinho, e o relógio diz o motivo: incorreto, aguarde N segundos, padrão, PIN do chip. Se a conexão cair no meio, o mesmo pedido é repetido e o celular não digita duas vezes. PIN e senha não são salvos nem vão para o log.

Limites: padrão é desenhado na imagem da tela; depois de reiniciar o celular, o PIN tem de ser digitado nele uma vez, porque o Android só libera o app depois disso. Celular com versão antiga do app aceita só o caminho antigo, sem resposta detalhada.

## Captura de tela

- **Leve (padrão)**: `AccessibilityService.takeScreenshot`, até 3 quadros por segundo; cai para 1 com a tela parada. Não pede permissão e funciona na tela de bloqueio.
- **Fluido (opcional)**: MediaProjection, cerca de 10 quadros por segundo. Pede "Iniciar gravação" no celular a cada uso, e o Android 15+ desliga ao bloquear. O app volta sozinho para o modo leve.

O relógio pede só a região visível, já no tamanho do relógio (fluxo: 1 pedido em andamento). Assim, zoom não custa banda extra. Enquanto o quadro novo não chega, o zoom é aplicado localmente.

## Bateria da tela de bloqueio

`core/src/test/.../RealUnlock.kt` é uma bateria contra um emulador ou celular de teste (ela troca a senha de bloqueio do aparelho). Com o app de debug instalado e o serviço de acessibilidade ligado, rode a classe `RealUnlock` com as variáveis descritas no topo do arquivo. Ela alterna tela apagada, acesa, sobras digitadas, senha errada seguida da certa e queda de conexão, e pergunta ao Android, não ao app, se abriu.

## Limitações conhecidas

- Telas marcadas como seguras (apps de banco, conteúdo DRM) não podem ser capturadas. No Android 14 ou mais novo o relógio avisa; antes do Android 14 o sistema não informa isso, e a imagem aparece só preta, sem aviso. Se houver um campo em foco, dá para escrever nele mesmo assim.
- O `targetSdk` do app do celular é 33, para que `ACQUIRE_CAUSES_WAKEUP` acorde a tela sem permissão especial. Para sideload isso é suficiente.
- Os dois apps precisam ser assinados com a mesma chave. A de release fica fora do repositório: crie um `keystore.properties`
  na raiz (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`); sem ele o build usa a chave debug da máquina, e aí
  phone e wear só conversam se os dois vierem da mesma máquina. Quem tinha uma cópia antiga assinada com outra chave
  precisa desinstalar uma vez antes de instalar a release.

## Compatibilidade entre versões

Relógio e celular atualizam separadamente. Cada lado anuncia o que sabe fazer ao conectar e ignora mensagens que não
conhece, então uma versão nova conversa com a 2.0.1. Só a edição de texto depende dos dois lados atualizados: com um celular
2.0.1, a tela Escrever insere texto, mas não mostra o que já está no campo.

## Atualização automática

Os dois apps usam o módulo `gl-updater` (cópia de `apps-hub/android/gl-updater`): ao abrir, se houver versão nova em
[apps.gustavolara.pro](https://apps.gustavolara.pro), **perguntam** se você quer atualizar; aceitando, baixam e instalam
por cima, sem desinstalar e sem perder dados. Ids no hub: `wearphone` (celular, canal `android`) e
`wearphone-wear` (relógio, canal `wearos`).

```bash
../apps-hub/publish.py android wearphone phone/build/outputs/apk/release/phone-release.apk
../apps-hub/publish.py android wearphone-wear wear/build/outputs/apk/release/wear-release.apk --channel wearos
```

## Licença

GPL-3.0. Veja [LICENSE](LICENSE).
