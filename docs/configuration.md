# Configuration reference

This page lists every setting of Keryx, with its default and its limits. To set Keryx up step by step, start from
[Install and run Keryx](guides/install.md).

## The file

Keryx reads one configuration file, `keryx.conf` in the current folder unless you name another. All settings stand
inside one `keryx { … }` section, in [HOCON](https://github.com/lightbend/config/blob/main/HOCON.md), a relaxed
form of JSON with comments. The smallest configuration has the default access list and one user:

```hocon
keryx {
  access.default = ["*"]
  users {
    script { channels = ["api"], token-sha256 = "SHA-256-OF-THE-TOKEN" }
  }
}
```

- An unknown key is an error, so a misspelt setting never passes unnoticed.
- Keryx starts only if the whole configuration is valid. Otherwise it lists every error and exits with code 2.
- A relative path is resolved against the configuration file's folder.
- A duration is a number with a unit: `s`, `m`, `h` or `d`. A size is a number of bytes, or has a unit: `16K`, `10M`.
- Keryx reads the file once, at start: restart it after a change.

Check a file without starting Keryx with `java -jar keryx.jar --check-config keryx.conf`. It prints the number of
users, the groups and who may write to whom, then `configuration ok`.

## The secrets file

The configuration never holds a secret. It names it, and the secrets file holds its value:

```
telegram-bot-token = "123456789:the-token-from-BotFather"
```

- Each line is `name = "value"`. The names are your choice, and the double quotes are required.
- Inside the quotes, write `\\` for a backslash and `\"` for a double quote.
- On Linux and macOS, Keryx refuses a secrets file that others can open: run `chmod 600 secrets.conf`. On Windows,
  keep it in a folder only you can open.
- Without a setting that names a secret, Keryx needs no secrets file.
- An error names the secret or the line, and never shows a value.

## General settings

| Setting          | Default          | Meaning                                                                  |
|------------------|------------------|--------------------------------------------------------------------------|
| `secrets-file`   | `"secrets.conf"` | The secrets file.                                                        |
| `store.path`     | `"keryx.db"`     | The SQLite database that keeps messages and statuses.                    |
| `store.retention` | `90d`           | How long a finished message is kept, from its arrival: at least `1d`, or `0` for ever. |
| `access.default` | required         | Who a user without its own `may-write` may write to: see [Access lists](#access-lists). |
| `admin`          | none             | The user told when Telegram or XMPP stops working and when it works again. |
| `groups.<name>`  | none             | The members of a group, as a list of users: see [Groups](#groups).       |

A message is finished when it was delivered, failed, or was read and acknowledged. Keryx never deletes one that
still waits for its recipient. A deleted message can no longer be answered with a reply. The database file does not
shrink, but its free room is used again.

A notice to the `admin` goes over the user's other channels, never over the one it is about. Give the admin at least
two channels, or `mcp` or `api`; without another channel, Keryx only logs the notice.

## Users

Each entry of `users` is one person or program. Its name is the alias others write to: 1 to 32 characters from `a-z`,
`0-9`, `_` and `-`, starting with a letter. Capital and small letters are the same.

| Setting                       | Default    | Meaning                                                           |
|-------------------------------|------------|-------------------------------------------------------------------|
| `users.<name>.channels`       | required   | The user's channels, in order of preference: see [Channels](#channels). |
| `users.<name>.token-sha256`   | none       | The SHA-256 of the user's token, as 64 lower-case hexadecimal digits. Required with `mcp` or `api`. |
| `users.<name>.token-scope`    | everything | What the token is good for. `"send"`: sending and listing the recipients; Keryx then keeps no statuses in the mailbox. `"read"`: reading and acknowledging the mailbox. |
| `users.<name>.webhook-secret` | none       | The name of the secret that signs the calls to the user's webhook. Required with a webhook. |
| `users.<name>.may-write`      | `access.default` | Who the user may write to: see [Access lists](#access-lists). |
| `users.<name>.intermediate-feedback` | by channel | Whether the user, when it sends to another user, is told of each channel that fails, and not only of the outcome. On by default if its first channel is `mcp` or `api`. |
| `users.<name>.public-key`     | none       | Reserved: it has no effect yet.                                   |

### Channels

| Channel  | In `channels`               | Notes                                                                 |
|----------|-----------------------------|-----------------------------------------------------------------------|
| Telegram | `"telegram:123456789"`      | The user's numeric Telegram ID. Needs `telegram`.                     |
| XMPP     | `"xmpp:anna@example.org"`   | The user's address. Needs `xmpp`.                                     |
| MCP      | `"mcp"`                     | The user reads its mailbox over MCP. Needs `token-sha256`.            |
| Web API  | `"api"`                     | The user reads its mailbox over the web API. Needs `token-sha256`.    |
| Webhook  | `"webhook:https://example.org/keryx"` | Keryx calls the URL. One per user; needs `webhook-secret`. `http` is accepted only for this machine. |

Keryx tries the channels in order, and uses the next one when a channel does not work. A Telegram ID, an XMPP
address, a webhook URL, a token or a webhook secret belongs to one user only.

### Access lists

`access.default` and `may-write` are lists of names. A user's own `may-write` replaces the default list.

| Entry           | Allows                                              |
|-----------------|-----------------------------------------------------|
| A user's name   | That user                                           |
| A group's name  | The group, and each of its members                  |
| An asterisk, `"*"` | Every user and every group                       |

An empty list, `[]`, allows nobody. Being allowed to write to every member does not allow the group itself.

### Groups

A message to a group reaches every member except its sender. A group has at least one member and at most
`limits.max-group-members`, and no user has the same name.

```hocon
users {
  anna { channels = ["api"], token-sha256 = "SHA-256-OF-THE-TOKEN" }
  bruno {
    channels = ["api"]
    token-sha256 = "SHA-256-OF-THE-TOKEN"
    may-write = ["team"]
  }
}
groups {
  team = ["anna", "bruno"]
}
```

## HTTP server

The HTTP server carries MCP, at `/mcp`, and the web API, at `/api/v1`.

| Setting                    | Default       | Meaning                                                            |
|----------------------------|---------------|--------------------------------------------------------------------|
| `http.host`                | `"127.0.0.1"` | The address Keryx listens on. `0.0.0.0` is every address of the machine. |
| `http.port`                | `8080`        | The port, from 1 to 65535.                                         |
| `http.tls.keystore`        | none          | A PKCS#12 file with the key and the certificate. With it, Keryx speaks HTTPS only. |
| `http.tls.password-secret` | none          | The name of the secret with the keystore's password. Required with a keystore. |
| `http.allow-plaintext`     | `false`       | Whether Keryx may serve other machines without TLS. Tokens and messages then cross the network in clear. |
| `http.docs`                | `false`       | Whether Keryx serves the web API's documentation at `/docs/`, to anyone who can reach the port. |

If other machines can reach `http.host`, Keryx starts only with `http.tls` or with `allow-plaintext = true`. See
[Serve other machines over HTTPS](guides/https.md).

## Telegram

| Setting                     | Default  | Meaning                                                                |
|-----------------------------|----------|------------------------------------------------------------------------|
| `telegram.bot-token-secret` | none     | The name of the secret with the bot's token. Required if a user has a Telegram channel. |
| `telegram.allow-bots`       | `false`  | Whether a configured user may be a Telegram bot.                       |

See [Set up Telegram](guides/telegram.md).

## XMPP

| Setting                | Default  | Meaning                                                                     |
|------------------------|----------|-----------------------------------------------------------------------------|
| `xmpp.jid`             | none     | The address of Keryx's own account. Required if a user has an XMPP channel. |
| `xmpp.password-secret` | none     | The name of the secret with the account's password. Required with `jid`.    |
| `xmpp.host`            | from DNS | The server to connect to, when DNS does not lead to it from the address.    |
| `xmpp.port`            | `5222`   | The server's port, from 1 to 65535. Needs `host`.                           |

See [Set up XMPP](guides/xmpp.md).

## Delivery

The `engine` settings say how hard Keryx tries. The defaults suit a small installation.

| Setting                       | Default | Meaning                                                               |
|-------------------------------|---------|-----------------------------------------------------------------------|
| `engine.attempts-per-channel` | `3`     | How many times Keryx tries one channel before the next one.           |
| `engine.backoff`              | `1s`    | The wait after the first failed attempt. It doubles after each one.   |
| `engine.max-backoff`          | `10s`   | The longest wait on one channel, at least `backoff`. If a channel asks for a longer one, Keryx uses the next channel. |
| `engine.breaker-threshold`    | `5`     | After how many failures in a row Keryx stops using a channel for a while. |
| `engine.breaker-open-for`     | `1m`    | How long that while is.                                               |
| `engine.retry-interval`       | `5m`    | When every channel of a user failed: the time between two new rounds. |
| `engine.retry-ttl`            | `1h`    | How long those rounds go on before the message fails. `0` fails it at once. |
| `engine.mailbox-max-items`    | `1000`  | The most items a mailbox holds until they are acknowledged.           |
| `engine.mailbox-max-bytes`    | `10M`   | The most bytes those items hold.                                      |
| `engine.workers`              | `8`     | How many deliveries run at once.                                      |
| `engine.queue-capacity`       | `1000`  | How many deliveries wait for a worker. Further ones are tried later.  |
| `engine.tick`                 | `5s`    | How often Keryx looks for deliveries that are due again.              |
| `engine.max-parts`            | `6`     | The most parts a long message is split into on Telegram, which takes 4096 characters at a time. Beyond them, it is cut. |
| `engine.notice-interval`      | `15m`   | The shortest time between two notices to the admin that the same channel does not work. |

Every count is at least 1, and every duration is more than zero except where the table allows `0`.

## Limits

The `limits` settings protect Keryx and its users from floods and from guessed tokens.

| Setting                         | Default | Meaning                                                             |
|---------------------------------|---------|---------------------------------------------------------------------|
| `limits.sender-per-minute`      | `30`    | Messages per minute from one user.                                  |
| `limits.pair-per-minute`        | `10`    | Messages per minute from one user to the same recipient.            |
| `limits.duplicate-window`       | `10m`   | How long Keryx refuses an identical message between the same two users. `0` turns this off. |
| `limits.max-body-bytes`         | `16K`   | The longest message, in bytes of UTF-8.                             |
| `limits.ip-per-minute`          | `60`    | HTTP requests per minute from one IP address.                       |
| `limits.auth-failures`          | `5`     | How many wrong tokens lock an IP address out.                       |
| `limits.auth-window`            | `15m`   | The time within which those failures count together.                |
| `limits.lockout-for`            | `15m`   | How long the address stays locked out.                              |
| `limits.max-keys`               | `10000` | The most IP addresses the HTTP limits track at once.                |
| `limits.ignored-log-per-minute` | `10`    | The most log lines per minute about ignored messages and requests.  |
| `limits.max-group-members`      | `20`    | The most members of a group.                                        |

Every count is at least 1, and every duration is more than zero except where the table allows `0`.
