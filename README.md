<p align="center"><img src="docs/images/logo.png" alt="Keryx, message relay" width="280"></p>

# Keryx

Keryx relays short text messages between the people and programs you configure. People write on Telegram or XMPP.
Programs connect over MCP, as an LLM agent does, or over a web API, or are called at a webhook. Keryx delivers each
message on the recipient's preferred channel, retries when a channel is down, and tells the sender the outcome.

The name is the Greek κῆρυξ, "herald".

## Status

Keryx is in early development and has no release yet. It supports five channels:

| Channel | How Keryx delivers                          | How a user writes to Keryx                          | Guide |
|---------|---------------------------------------------|-----------------------------------------------------|-------|
| Telegram | Keryx sends the message to the user        | A chat with a bot, with [commands](docs/chat-commands.md) | [Set up Telegram](docs/guides/telegram.md) |
| XMPP    | Keryx sends the message to the user         | A chat with Keryx's account, with the same commands | [Set up XMPP](docs/guides/xmpp.md) |
| MCP     | The client reads its mailbox when it polls  | Streamable HTTP at `/mcp`, with a bearer token      | [Connect an MCP client](docs/guides/mcp.md) |
| Web API | The program reads its mailbox when it polls | JSON over HTTP at `/api/v1`, with a bearer token    | [Use the web API](docs/guides/web-api.md) |
| Webhook | Keryx calls the program's URL               | It does not: add the web API to answer              | [Receive messages at a webhook](docs/guides/webhooks.md) |

Signal and a web interface are planned.

## Start

You need JDK 25 to run Keryx, and sbt 2.1.4 to build it.

1. Build `keryx.jar` with `sbt app/assembly`, as [Install and run Keryx](docs/guides/install.md) describes.
2. Write `keryx.conf` with your users and their channels. Each guide in the table starts with a complete one.
3. Check it, then run Keryx:
   ```
   java -jar keryx.jar --check-config keryx.conf
   java -jar keryx.jar keryx.conf
   ```

The [configuration reference](docs/configuration.md) lists every setting with its default. To let other machines reach
Keryx, see [Serve other machines over HTTPS](docs/guides/https.md).

## Security

- Keryx relays only between the users in its configuration, and only as the access lists allow. It does not answer
  strangers.
- Keryx refuses to serve other machines over plain HTTP, unless the configuration allows it.
- Keryx limits messages per sender and per pair of users, requests per IP address, and the size of a message.
  Repeated failed logins lock an address out for a while. See [Limits](docs/configuration.md#limits).
- Keryx reads every message it relays: end-to-end encryption on a channel ends at Keryx, and encrypted XMPP chats do
  not work yet.
- Messages are stored unencrypted in `keryx.db`. On Linux and macOS Keryx creates it readable by its owner only, and
  warns at start if others may use it. On Windows, keep it in a folder only you can open.

## License

Apache License 2.0: see [LICENSE](LICENSE) and [NOTICE](NOTICE).

## Credits

Keryx's logo and banner were created with Inkscape from the following elements:

- **Galatia font** — Copyright (c) 1995-2009, SIL International (http://scripts.sil.org/) and licensed under the SIL Open Font License, Version 1.1 (available at 1001freefonts.com)
- **AI-generated graphic elements** — created on huggingface.co with Attanasi/qwen-qwen-image-2-1-turbo, vectorized in Inkscape and manually adapted by the author
