# Use the web API

This guide lets a script or a program send and receive messages with plain HTTP requests. You need Keryx's jar in a
folder: see [Install and run Keryx](install.md).

## 1. Write the configuration

[Create a token](install.md#create-a-token) for the program. Then create `keryx.conf` beside `keryx.jar`, with the
token's SHA-256:

```hocon
keryx {
  http { docs = true }
  access.default = ["*"]
  users {
    script {
      channels = ["api"]
      token-sha256 = "SHA-256-OF-THE-TOKEN"
    }
  }
}
```

Start Keryx: `java -jar keryx.jar keryx.conf`.

If a program only sends, limit its token with `token-scope = "send"`: a stolen token then cannot read the mailbox.
The program is then not told what became of its messages. `"read"` does the opposite.

## 2. Send a message and read the mailbox

On Linux and macOS, with the token in place of `<token>`:

```
curl -H "Authorization: Bearer <token>" -d '{"to": "script", "text": "Hello"}' http://127.0.0.1:8080/api/v1/messages
curl -H "Authorization: Bearer <token>" http://127.0.0.1:8080/api/v1/mailbox
```

On Windows, in PowerShell:

```
$headers = @{ Authorization = "Bearer <token>" }
Invoke-RestMethod http://127.0.0.1:8080/api/v1/messages -Method Post -Headers $headers -Body '{"to": "script", "text": "Hello"}'
Invoke-RestMethod http://127.0.0.1:8080/api/v1/mailbox -Headers $headers | ConvertTo-Json -Depth 5
```

The first request answers with the message's `id`. The mailbox then holds the message, and a status such as
`stored for script via api`. To write to people, add them as the [Telegram](telegram.md) and [XMPP](xmpp.md) guides show.

## Requests

Every request carries the header `Authorization: Bearer <token>`.

| Request                    | What it does                                                            |
|----------------------------|-------------------------------------------------------------------------|
| `POST /api/v1/messages`    | Sends `text` to the user or group `to`. Optional: `via`, one of the recipient's channels, and `reply_to`, the `id` of the mailbox message you are answering. Answers 202 with the message's `id`; the outcome arrives later in the mailbox. |
| `GET /api/v1/recipients`   | Lists the users and groups you may write to.                            |
| `GET /api/v1/mailbox?max=` | Returns unacknowledged messages and statuses, oldest first: 20 by default, at most 100. `more` says whether others wait. |
| `POST /api/v1/mailbox/ack` | Removes the items whose IDs are in `ids` from the mailbox.              |

An item stays in the mailbox until it is acknowledged, so a program that stops halfway reads it again. A user with
both `mcp` and `api` has two separate mailboxes. An outcome goes to the one of the channel the message was sent from.

With `http { docs = true }` Keryx serves the full reference at <http://127.0.0.1:8080/docs/>, where you can also try
the requests, and its OpenAPI description at `/docs/docs.yaml`. Both are open to anyone who can reach the port.

## Errors

| Status | Meaning                                                                         |
|--------|---------------------------------------------------------------------------------|
| 400    | The request is malformed, or has an unknown field                               |
| 401    | The token is missing or wrong                                                   |
| 403    | The user has no `api` channel, the token's scope does not cover the request, or the address is locked out |
| 413    | The request is too long                                                         |
| 422    | Keryx did not accept the message; the answer says why                           |
| 429    | Too many requests from this address                                             |
