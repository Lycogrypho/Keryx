# Receive messages at a webhook

This guide has Keryx call your program when a message arrives, so that the program need not read a mailbox. You need
Keryx's jar in a folder: see [Install and run Keryx](install.md).

## 1. Create the signing secret

Keryx signs each call with a secret that it shares with your program, so that the program can refuse calls from
anybody else. On Linux and macOS:

```
openssl rand -base64 32
```

On Windows, in PowerShell:

```
$bytes = New-Object byte[] 32
[Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
[Convert]::ToBase64String($bytes)
```

Create `secrets.conf` beside `keryx.jar`, with the output. On Linux and macOS, run `chmod 600 secrets.conf`.

```
home-webhook = "the-output"
```

## 2. Write the configuration

[Create a token](install.md#create-a-token) too: the program uses it to send messages over the web API. Then create
`keryx.conf` in the same folder:

```hocon
keryx {
  access.default = ["*"]
  users {
    home {
      channels = ["webhook:http://localhost:9090/", "api"]
      webhook-secret = "home-webhook"
      token-sha256 = "SHA-256-OF-THE-TOKEN"
    }
  }
}
```

With `api` after the webhook, a message goes to the mailbox of the [web API](web-api.md) when the program does not
answer. Without `api`, leave `token-sha256` out: the program then only receives.

For a program on another machine the URL must use `https`. It cannot hold a user name, a password or a fragment.

## 3. Try it

1. Put the secret in the environment variable `KERYX_WEBHOOK_SECRET`. Then start the example receiver,
   [WebhookReceiver.java](../examples/WebhookReceiver.java), in the folder where that file is:
   ```
   java WebhookReceiver.java 9090
   ```
2. Start Keryx: `java -jar keryx.jar keryx.conf`.
3. Send a message to `home`, as [Use the web API](web-api.md#2-send-a-message-and-read-the-mailbox) shows, with
   `"to": "home"`. The receiver prints the message and `valid signature`.

## What Keryx sends

Each call is a POST whose body is one item, in JSON, as the mailbox of the web API shows it. The signature follows
[Standard Webhooks](https://www.standardwebhooks.com/), which has libraries to check it in many languages:

| Header              | Content                                                                         |
|---------------------|---------------------------------------------------------------------------------|
| `webhook-id`        | The message's ID. A message can arrive twice: skip an ID you already have.      |
| `webhook-timestamp` | The time of the call, in seconds since 1970. Refuse a call that is minutes old. |
| `webhook-signature` | `v1,` and the Base64 of the HMAC-SHA256 of `<id>.<timestamp>.<body>`            |

## What to answer

Answer within 20 seconds.

| Your answer                            | What Keryx does                                             |
|----------------------------------------|-------------------------------------------------------------|
| 200 to 299                             | Takes the message as delivered                              |
| 408, 425, 429, 5xx, or none in time    | Tries again, then uses the user's next channel              |
| Any other, redirects included          | Takes it as a refusal, and uses the user's next channel     |

If no channel works, Keryx goes on trying for an hour by default: see
[Delivery](../configuration.md#delivery).
