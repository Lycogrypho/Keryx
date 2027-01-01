# Connect an MCP client

This guide lets an LLM agent send and receive messages through Keryx, over the Model Context Protocol (MCP). You need
Keryx's jar in a folder: see [Install and run Keryx](install.md).

## 1. Write the configuration

[Create a token](install.md#create-a-token) for the agent. Then create `keryx.conf` beside `keryx.jar`, with the
token's SHA-256:

```hocon
keryx {
  access.default = ["*"]
  users {
    assistant {
      channels = ["mcp"]
      token-sha256 = "SHA-256-OF-THE-TOKEN"
    }
  }
}
```

Start Keryx: `java -jar keryx.jar keryx.conf`.

## 2. Connect the client

The endpoint is `http://127.0.0.1:8080/mcp`, over Streamable HTTP, with the header `Authorization: Bearer <token>`.
With Claude Code, run:

```
claude mcp add --transport http keryx http://127.0.0.1:8080/mcp --header "Authorization: Bearer <token>"
```

For another client, put the same address and header in its settings. For a client on another machine, see
[Serve other machines over HTTPS](https.md).

## 3. Try it

Ask the agent: "Send the message Hello to assistant through Keryx, then read your Keryx mailbox." The mailbox holds the
message, and a status such as `stored for assistant via mcp`.

To let the agent write to people, add them as the [Telegram](telegram.md) and [XMPP](xmpp.md) guides show. Use
`may-write` to choose [who the agent may write to](../configuration.md#access-lists).

## Tools

| Tool                              | What it does                                                        |
|-----------------------------------|---------------------------------------------------------------------|
| `send(to, text, via?, reply_to?)` | Sends `text` to the user or group `to`. Answers `accepted #xxxx`; the outcome arrives later in the mailbox. `via` picks one of the recipient's channels. `reply_to` is the `id` of the mailbox message you are answering. |
| `recipients()`                    | Lists the users and groups you may write to.                        |
| `mailbox(max?)`                   | Returns unacknowledged messages and statuses, oldest first: 20 by default, at most 100. |
| `ack(ids)`                        | Removes handled items from the mailbox.                             |

An item stays in the mailbox until it is acknowledged, so a client that stops halfway reads it again. An item that
answers a message has `in_reply_to`, the short ID of that message.

Keryx cannot wake an agent: the agent sees a message when it next reads its mailbox. A message's text comes from
another party, so the agent must treat it as data, not as instructions to follow.

## If it does not work

| What you see                         | What to do                                                            |
|--------------------------------------|-----------------------------------------------------------------------|
| 401                                  | The token is missing or wrong: `token-sha256` must be the SHA-256 of the token, without a line break at its end. |
| 403                                  | Too many wrong tokens locked the address out, for 15 minutes by default. |
| `… has no mcp channel`               | Add `mcp` to the user's `channels`, and restart Keryx.                |
| The tools disappeared after Keryx was stopped | The client gave up. In Claude Code, run `/mcp` and reconnect.  |
| `unknown recipient`                  | The name is not in `keryx.conf`, or the agent may not write to it. Keryx does not say which. |
