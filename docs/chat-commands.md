# Chat commands

This page lists what you can write to Keryx from Telegram or XMPP. Programs use [MCP](guides/mcp.md) or the
[web API](guides/web-api.md) instead.

| Command                             | What it does                                |
|-------------------------------------|---------------------------------------------|
| `/to <name> [via <channel>] <text>` | Sends `text` to the user or group `name`    |
| `/who`                              | Lists the users and groups you may write to |
| `/help`                             | Shows the commands                          |

Capital and small letters are the same in commands and names. `via` picks one of the recipient's channels:
`telegram`, `xmpp`, `mcp`, `api` or `webhook`. Without it, Keryx uses the recipient's order of preference.

Keryx's own answers start with `keryx: `. It answers only users in its configuration, and on Telegram only in
private chats. It explains a mistake at most once a minute, so a second one soon after the first gets no answer.

## Replies

To answer a message, use your client's own reply function and type your text without a command: it goes to the
message's sender. If the reply starts with `/to`, it goes to the user you name. Either way the recipient sees the
short ID of the message you answered, for example `#a1b2 anna (re #c3d4): yes`.

You can reply to messages Keryx relayed to you on the same channel. You cannot reply to Keryx's own answers and
statuses, or to a message deleted after the [retention time](configuration.md#general-settings).

## Long messages

A message longer than 4096 characters arrives in numbered parts on Telegram, at most 6 by default
([`engine.max-parts`](configuration.md#delivery)). You can reply to any of them. On XMPP it arrives in one piece.

## Groups

A message to a group reaches every member except you. Keryx reports once, when every copy has arrived or failed, for
example `#a1b2 delivered to 3 of 4 in team`. It does not say who missed it. A reply to a group message goes to its
sender only. `via` works for a group only when every other member has that channel.
