<p align="center"><img src="docs/images/logo.png" alt="Keryx, message relay" width="280"></p>

# Keryx

Keryx relays short text messages between the people and programs you configure. People write on
Telegram or XMPP; programs connect over MCP, as an LLM agent does, or over a web API, or are called at a webhook. Keryx delivers each message on the
recipient's preferred channel, retries when a channel is down, and tells the sender the outcome.

The name is the Greek κῆρυξ, "herald".

## Status

Keryx is in early development and has no release yet. It supports five channels:

| Channel  | How Keryx delivers                      | How a user writes to Keryx                     |
|----------|-----------------------------------------|------------------------------------------------|
| Telegram | Keryx sends the message to the user     | A bot, with the commands `/to`, `/who`, `/help` |
| XMPP     | Keryx sends the message to the user     | A chat with Keryx's account, with the same commands |
| MCP      | The client reads its mailbox when it polls | Streamable HTTP at `/mcp`, with a bearer token |
| Web API  | The program reads its mailbox when it polls | JSON over HTTP at `/api/v1`, with a bearer token |
| Webhook  | Keryx calls the program's URL           | It does not: add the web API to answer         |

Signal and a web interface are planned.

## Requirements

- JDK 25 to run Keryx; sbt 2.1.4 to build it.
- For Telegram: a bot created with BotFather, and its token.
- For XMPP: an account for Keryx on a server that offers TLS, and its password.

## Build

```
sbt app/assembly
```

The runnable jar is `target/out/jvm/scala-3.10.1/keryx-app/keryx.jar`.

## Configure

1. Copy `keryx.sample.conf` to `keryx.conf`, and `secrets.sample.conf` to `secrets.conf`.
   `secrets.conf` holds the bot token: make it readable by its owner only. Without a `telegram`
   section, Keryx needs no secrets file.
2. In `keryx.conf`, list the users under `users`. Give each user its channels in order of
   preference: `telegram:<numeric Telegram user ID>`, `xmpp:<address>`, `mcp`, `api` or `webhook:<URL>`.
3. Set who may write to whom: `access.default` for everyone, `may-write` for one user. `["*"]`
   allows every user and group; `[]` allows none. To send one message to several users, define a
   group under `groups`, such as `team = ["anna", "owner"]`. A group's name in a list allows the
   group and each of its members.
4. Give each `mcp` or `api` user a token. Choose a long random string for the client, and put its
   SHA-256, in lower-case hex, in the user's `token-sha256`. Keryx never stores the token itself.
   ```
   printf '%s' 'the-token' | sha256sum
   ```
   Optionally, limit the token with `token-scope`: `"send"` only sends and lists the recipients,
   `"read"` only reads and acknowledges the mailbox.
5. Optionally, name a user as `admin`. Keryx tells that user when Telegram or XMPP stops working and
   when it works again, over the user's other channels: give the admin at least two, or `mcp` or `api`.
6. Check the configuration. Keryx lists every error, or prints the number of users, the
   groups and who may write to whom.
   ```
   java -jar keryx.jar --check-config keryx.conf
   ```

Keryx rejects unknown keys. Relative paths (`store.path`, `secrets-file`, `http.tls.keystore`) are
resolved against the configuration file's folder. The sample lists every setting with its default.

## Run

```
java -jar keryx.jar keryx.conf
```

Without a file name, Keryx reads `keryx.conf` in the current folder. It listens on
`127.0.0.1:8080` (`http.host`, `http.port`) and keeps messages in `keryx.db` (`store.path`).
It stops cleanly on Ctrl+C or SIGTERM. Logs go to standard error.

Keryx deletes a message 90 days after it came in (`store.retention`; `0` keeps every message), if it was delivered,
failed, or was read and acknowledged. It never deletes a message that still waits for its recipient. A deleted
message can no longer be answered with a reply. The file does not shrink, but its free room is used again.

| Exit code | Meaning                                   |
|-----------|-------------------------------------------|
| 0         | Success                                   |
| 2         | An error in the configuration or secrets  |
| 64        | Wrong command-line arguments              |

## Connect an MCP client

The endpoint is `http://127.0.0.1:8080/mcp`, with the header `Authorization: Bearer <token>`.
For example, with Claude Code:

```
claude mcp add --transport http keryx http://127.0.0.1:8080/mcp --header "Authorization: Bearer <token>"
```

| Tool               | What it does                                                                    |
|--------------------|---------------------------------------------------------------------------------|
| `send(to, text, via?, reply_to?)` | Sends `text` to the user or group `to`. Answers `accepted #xxxx`; the outcome arrives later in the mailbox. `reply_to` is the `id` of the mailbox message you are answering. |
| `recipients()`     | Lists the users and groups you may write to.                                    |
| `mailbox(max?)`    | Returns unacknowledged messages and statuses, oldest first: 20 by default, at most 100. |
| `ack(ids)`         | Removes handled items from the mailbox.                                         |

An item stays in the mailbox until it is acknowledged, so a client that stops halfway reads it
again. An item that answers a message has `in_reply_to`, the short ID of that message.

## Use the web API

A program without MCP sends and receives with plain HTTP requests. Its user needs the channel `api` and a
token. Every request carries the header `Authorization: Bearer <token>`.

```
curl -H "Authorization: Bearer <token>" -d '{"to": "anna", "text": "The backup is done"}' http://127.0.0.1:8080/api/v1/messages
```

| Request                    | What it does                                                            |
|----------------------------|-------------------------------------------------------------------------|
| `POST /api/v1/messages`    | Sends `text` to the user or group `to`. Optional: `via`, `reply_to`. Answers 202 with the message's `id`; the outcome arrives later in the mailbox. |
| `GET /api/v1/recipients`   | Lists the users and groups you may write to.                            |
| `GET /api/v1/mailbox?max=` | Returns unacknowledged messages and statuses, oldest first: 20 by default, at most 100. `more` says whether others wait. |
| `POST /api/v1/mailbox/ack` | Removes the items whose IDs are in `ids` from the mailbox.              |

A user with both `mcp` and `api` has two separate mailboxes. An outcome goes to the one of the channel the
message was sent from.

| Status | Meaning                                                                         |
|--------|---------------------------------------------------------------------------------|
| 400    | The request is malformed, or has an unknown field                               |
| 401    | The token is missing or wrong                                                   |
| 403    | The user has no `api` channel, the token's scope does not cover the request, or the address is locked out |
| 413    | The request is too long                                                         |
| 422    | Keryx did not accept the message; the answer says why                           |
| 429    | Too many requests from this address                                             |

With `http { docs = true }` Keryx serves the full reference at `/docs/`, where you can also try the requests,
and its OpenAPI description at `/docs/docs.yaml`. Both are open to anyone who can reach the port.

## Be called at a webhook

Instead of reading a mailbox, a program can have Keryx call it when a message arrives.

1. Make a secret with `openssl rand -base64 32`, and put it in `secrets.conf`, here as `home-webhook`. Give the
   same secret to the program.
2. Name the URL and the secret in `keryx.conf`. The URL must use `https`, except to this machine (`localhost` or
   `127.0.0.1`). With `api` after it, a message goes to the mailbox of the web API when the program does not
   answer, and the program can send as well.
   ```
   home {
     channels = ["webhook:https://home.example.org/keryx", "api"]
     webhook-secret = "home-webhook"
     token-sha256 = "..."
   }
   ```

Keryx sends a POST whose body is one item, as the mailbox of the web API shows it. Answer with a status from 200 to
299 within 20 seconds. Keryx tries again after a timeout, 408, 425, 429 or 5xx; it takes any other status as a
refusal, and follows no redirect.

The calls are signed as [Standard Webhooks](https://www.standardwebhooks.com/) describes, and there are libraries
that check them in many languages:

| Header              | Content                                                                    |
|---------------------|----------------------------------------------------------------------------|
| `webhook-id`        | The message's ID. A message can arrive twice: skip an ID you already have. |
| `webhook-timestamp` | The time of the call, in seconds since 1970. Refuse a call that is minutes old. |
| `webhook-signature` | `v1,` and the Base64 of the HMAC-SHA256 of `<id>.<timestamp>.<body>`       |

[WebhookReceiver.java](docs/examples/WebhookReceiver.java) shows the calls it gets and checks their signature.
Run it with the secret in the environment variable `KERYX_WEBHOOK_SECRET`, and `webhook:http://localhost:9090/` as
the channel:

```
java docs/examples/WebhookReceiver.java 9090
```

## Serve other machines

By default only programs on the same machine can reach Keryx. On any other address Keryx requires
HTTPS, because the tokens would otherwise cross the network in clear.

1. Create a key and a self-signed certificate with the JDK's `keytool`. Name every address the
   clients use. `keytool` asks for a password.
   ```
   keytool -genkeypair -alias keryx -keyalg EC -validity 825 -dname CN=keryx -ext "SAN=dns:my-host,ip:192.168.1.10" -storetype PKCS12 -keystore keryx.p12
   ```
2. Put the password in `secrets.conf` as `keystore-password`, and name the keystore in `keryx.conf`:
   ```
   http {
     host = "0.0.0.0", port = 8443
     tls { keystore = "keryx.p12", password-secret = "keystore-password" }
   }
   ```
3. Export the certificate and give it to the clients, which must trust it. The keystore holds the
   private key: never copy it to a client.
   ```
   keytool -exportcert -rfc -alias keryx -keystore keryx.p12 -file keryx.pem
   ```
   Claude Code and other Node.js programs read it from the environment variable
   `NODE_EXTRA_CA_CERTS=<path to keryx.pem>`.

Alternatively, keep Keryx on `127.0.0.1` behind a reverse proxy on the same machine that adds TLS.
Every request then comes from the proxy's address, so the limits per IP address count all clients
together.

`http.allow-plaintext = true` lets Keryx serve other machines without TLS. Use it only on a network
where nobody can listen.

## Use Keryx from Telegram

Start a chat with the bot first: a bot can write only to users who have written to it.

| Command                              | What it does                                |
|--------------------------------------|---------------------------------------------|
| `/to <name> [via <channel>] <text>`  | Sends `text` to the user or group `name`    |
| `/who`                               | Lists the users and groups you may write to |
| `/help`                              | Shows the commands                          |

To answer a message Keryx relayed to you, use Telegram's Reply and type your text without a command:
it goes to the message's sender. With `/to`, a reply goes to the user you name. Either way the
recipient sees the short ID of the message you answered, for example `#a1b2 anna (re #c3d4): yes`.
Keryx can place only messages it relayed over Telegram, not its own replies and statuses.

A message longer than Telegram's 4096 characters arrives in numbered parts, at most 6 by default
(`engine.max-parts`). You can reply to any of them.

A message to a group reaches every member except you. Keryx reports once, when every copy has
arrived or failed, for example `#a1b2 delivered to 3 of 4 in team`; it does not say who missed it. A
reply to a group message goes to its sender only. `via` works for a group only when every other
member has that channel.

Keryx answers only users in its configuration, and only in private chats. Its own replies start
with `keryx: `.

## Use Keryx from XMPP

Create an account for Keryx on an XMPP server, and name it in `keryx.conf`:

```
xmpp { jid = "keryx@example.org", password-secret = "xmpp-password" }
```

Put its password in `secrets.conf` as `xmpp-password`. If DNS does not lead from the address to the
server, add `host` and, if it is not 5222, `port`. Then open a chat with Keryx's account: the commands
are the same as on Telegram, and so are native replies, if your client has them.

- The server must offer TLS with a certificate Java trusts. For a server with a self-signed
  certificate, start Keryx with `-Djavax.net.ssl.trustStore=<keystore with the certificate>`.
- Keryx cannot read OMEMO or OpenPGP yet. It does not relay an encrypted message, and tells its sender so. Until
  it can, turn encryption off in the chat with it: TLS still protects the messages on the network, but the XMPP
  servers can read them.
- Keryx reports a message as delivered when its own server has taken it. If the recipient's server
  refuses it later, Keryx only logs that.

## Security

- Keryx refuses to serve other machines over plain HTTP, unless the configuration allows it: see
  [Serve other machines](#serve-other-machines).
- Keryx limits messages per sender and per pair of users, requests per IP address, and the size
  of a message. Repeated failed logins lock an address out for a while. The sample lists the
  limits.
- Keryx reads every message it relays: end-to-end encryption on a channel ends at Keryx. Messages
  are stored unencrypted in `keryx.db`. On Linux and macOS Keryx creates it readable by its owner only,
  and warns at start if others may use it; on Windows, keep it in a folder only you can open.

## License

Apache License 2.0: see [LICENSE](LICENSE) and [NOTICE](NOTICE).

## Credits

Keryx's logo and banner were created with Inkscape from the following elements:

- **Galatia font** — Copyright (c) 1995-2009, SIL International (http://scripts.sil.org/) and licensed under the SIL Open Font License, Version 1.1 (available at 1001freefonts.com)
- **AI-generated graphic elements** — created on huggingface.co with Attanasi/qwen-qwen-image-2-1-turbo, vectorized in Inkscape and manually adapted by the author
