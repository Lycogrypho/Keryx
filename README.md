<p align="center"><img src="docs/images/logo.png" alt="Keryx, message relay" width="280"></p>

# Keryx

Keryx relays short text messages between the people and programs you configure. People write on
Telegram; programs, such as an LLM agent, connect over MCP. Keryx delivers each message on the
recipient's preferred channel, retries when a channel is down, and tells the sender the outcome.

The name is the Greek κῆρυξ, "herald".

## Status

Keryx is in early development and has no release yet. It supports two channels:

| Channel  | How Keryx delivers                      | How a user writes to Keryx                     |
|----------|-----------------------------------------|------------------------------------------------|
| Telegram | Keryx sends the message to the user     | A bot, with the commands `/to`, `/who`, `/help` |
| MCP      | The client reads its mailbox when it polls | Streamable HTTP at `/mcp`, with a bearer token |

XMPP, Signal, an HTTP API and a web interface are planned.

## Requirements

- JDK 25 to run Keryx; sbt 2.1.4 to build it.
- For Telegram: a bot created with BotFather, and its token.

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
   preference: `telegram:<numeric Telegram user ID>` or `mcp`.
3. Set who may write to whom: `access.default` for everyone, `may-write` for one user. `["*"]`
   allows every user and group; `[]` allows none. To send one message to several users, define a
   group under `groups`, such as `team = ["anna", "owner"]`. A group's name in a list allows the
   group and each of its members.
4. Give each MCP user a token. Choose a long random string for the MCP client, and put its
   SHA-256, in lower-case hex, in the user's `token-sha256`. Keryx never stores the token itself.
   ```
   printf '%s' 'the-token' | sha256sum
   ```
5. Check the configuration. Keryx lists every error, or prints the number of users, the
   groups and who may write to whom.
   ```
   java -jar keryx.jar --check-config keryx.conf
   ```

Keryx rejects unknown keys. Relative paths (`store.path`, `secrets-file`) are resolved against the
configuration file's folder. The sample lists every setting with its default.

## Run

```
java -jar keryx.jar keryx.conf
```

Without a file name, Keryx reads `keryx.conf` in the current folder. It listens on
`127.0.0.1:8080` (`http.host`, `http.port`) and keeps messages in `keryx.db` (`store.path`).
It stops cleanly on Ctrl+C or SIGTERM. Logs go to standard error.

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

## Security

- HTTP is plaintext. Keep the default address `127.0.0.1`, or put a TLS reverse proxy in front.
  Keryx logs a warning when it listens on any other address.
- Keryx limits messages per sender and per pair of users, requests per IP address, and the size
  of a message. Repeated failed logins lock an address out for a while. The sample lists the
  limits.
- Keryx reads every message it relays: end-to-end encryption on a channel ends at Keryx. Messages
  are stored unencrypted in `keryx.db`.

## License

Apache License 2.0: see [LICENSE](LICENSE) and [NOTICE](NOTICE).

## Credits

Keryx's logo and banner were created with Inkscape from the following elements:

- **Galatia font** — Copyright (c) 1995-2009, SIL International (http://scripts.sil.org/) and licensed under the SIL Open Font License, Version 1.1 (available at 1001freefonts.com)
- **AI-generated graphic elements** — created on huggingface.co with Attanasi/qwen-qwen-image-2-1-turbo, vectorized in Inkscape and manually adapted by the author
