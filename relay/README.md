# Relay do Wear Remote Phone (WebSocket)

Encaminha os dados entre o celular e o relógio quando eles não estão na mesma rede. Não consegue ler nada: o conteúdo é
cifrado de ponta a ponta (HMAC mútuo + AES-256-GCM) com uma chave que só os dois aparelhos têm.

- Node.js 24+, sem dependências
- `GET /health`
- `GET /wearphone/ws?role=phone|watch&room=<64 hex>[&id=<aparelho>]` com `Authorization: Bearer <senha>`

## Senha obrigatória

O servidor **não inicia** sem `WEARPHONE_TOKEN_HASH`. Ele guarda só o SHA-256; a senha é digitada uma vez no app do celular
(Acesso de longe) e o relógio a recebe do celular. Ela só é aceita no cabeçalho `Authorization`, nunca na URL.

| Variável | Padrão | Descrição |
|----------|--------|-----------|
| `WEARPHONE_TOKEN_HASH` | *(obrigatória)* | SHA-256 hex da senha |
| `WEARPHONE_TRUSTED_PROXIES` | *(vazio)* | IPs ou CIDRs do proxy, separados por vírgula. Só deles o `X-Forwarded-For` é aceito |
| `WEARPHONE_MAX_ROOMS` | `64` | Salas ao mesmo tempo |
| `PORT` / `BIND` | `8787` / `0.0.0.0` | Escuta |
| `WEARPHONE_DEV_NO_TOKEN` | *(vazio)* | `1` aceita sem senha. **Só em desenvolvimento** |

Por IP: 10 senhas erradas bloqueiam por 1 minuto (429), 120 pedidos por minuto e 32 conexões abertas.

Respostas: `401` senha ausente ou errada, `409` outro relógio está usando este celular, `429` muitas tentativas,
`503` servidor cheio.

## Publicar atrás do Caddy (Docker)

O Caddy precisa estar em contêiner, numa rede Docker que este serviço também usa (`caddy-net` por padrão).

1. Copie `server.ts`, `Dockerfile`, `.dockerignore` e `compose.yaml` para uma pasta própria no servidor
   (ex.: `~/wearphone-relay`).

2. Gere a senha no **seu computador** e guarde fora do repositório. O primeiro comando mostra a senha; só o hash vai para o servidor:

   ```bash
   umask 077
   node -e 'const c=require("node:crypto"),a="abcdefghjkmnpqrstuvwxyz23456789";console.log(Array.from({length:5},()=>Array.from({length:5},()=>a[c.randomInt(a.length)]).join("")).join("-"))' | tee senha-relay.txt
   tr -d '\n' < senha-relay.txt | sha256sum | cut -d' ' -f1
   ```

3. No servidor, descubra a sub-rede do proxy e crie o `.env` (permissão 600):

   ```bash
   cd ~/wearphone-relay && umask 077
   SUBREDE=$(docker network inspect caddy-net --format '{{(index .IPAM.Config 0).Subnet}}')
   printf 'WEARPHONE_TOKEN_HASH=%s\nWEARPHONE_TRUSTED_PROXIES=%s\n' "$HASH" "$SUBREDE" > .env
   docker compose up -d --build
   docker inspect wearphone-relay --format '{{.State.Health.Status}}'   # healthy
   ```

4. No Caddyfile, a rota de caminho entra **antes** do proxy que já existe no domínio, que segue atendendo o resto:

   ```caddyfile
   projetos.gustavolara.pro {
       header Strict-Transport-Security "max-age=31536000"
       handle /wearphone/ws {
           reverse_proxy wearphone-relay:8787
       }
       handle {
           reverse_proxy project-otg-relay:8787
       }
   }
   ```

   ```bash
   cp /opt/caddy/Caddyfile /opt/caddy/Caddyfile.antes-wearphone
   docker exec caddy caddy validate --config /etc/caddy/Caddyfile
   docker exec caddy caddy reload --config /etc/caddy/Caddyfile
   ```

5. Confira de fora (a senha vem do arquivo, para não ficar no histórico):

   ```bash
   U="https://projetos.gustavolara.pro/wearphone/ws?role=watch&room=$(openssl rand -hex 32)"
   H=(-H 'Connection: Upgrade' -H 'Upgrade: websocket' -H 'Sec-WebSocket-Version: 13' -H "Sec-WebSocket-Key: $(openssl rand -base64 16)")
   curl -s --http1.1 -m 3 -o /dev/null -w '%{http_code}\n' "${H[@]}" "$U"                                                  # 401
   printf 'header = "Authorization: Bearer %s"\n' "$(cat senha-relay.txt)" | \
     curl -s --http1.1 -m 3 -o /dev/null -w '%{http_code}\n' -K - "${H[@]}" "$U"                                           # 101
   ```

6. No celular: **Acesso de longe** › **Senha do acesso** › **Salvar**. Abra o app no relógio uma vez perto do celular, para ele
   receber a senha.

Trocar a senha: gere outra, atualize o `.env`, `docker compose up -d`, e digite a nova no celular.

Domínio só para o relay: veja [`Caddyfile`](Caddyfile). No app, informe `wss://seu-dominio/wearphone/ws` em Avançado.
Use sempre `wss://`: em `ws://` a senha viaja aberta (o conteúdo da tela continua cifrado).

## Desenvolvimento

```bash
node --test server.test.ts
WEARPHONE_DEV_NO_TOKEN=1 BIND=127.0.0.1 node server.ts
```
