# Install and run Keryx

This guide takes you from an empty folder to a running Keryx. Then follow the guide of each channel you want.

## Before you start

You need JDK 25 to run Keryx, and sbt 2.1.4 to build it. Check the JDK with `java -version`.

## 1. Build the jar

In the folder with Keryx's source code, run:

```
sbt app/assembly
```

Copy `target/out/jvm/scala-3.10.1/keryx-app/keryx.jar` to a new folder. The configuration, the secrets and the
database go in that folder too, so make it one that only you can open.

## 2. Write the configuration

Create `keryx.conf` in the new folder. Each channel guide starts with a complete one:

| To reach                                   | Follow                                    |
|--------------------------------------------|-------------------------------------------|
| A person on Telegram                       | [Set up Telegram](telegram.md)            |
| A person on XMPP                           | [Set up XMPP](xmpp.md)                    |
| An LLM agent, such as Claude Code          | [Connect an MCP client](mcp.md)           |
| A script or a program                      | [Use the web API](web-api.md)             |
| A program that is called at a URL          | [Receive messages at a webhook](webhooks.md) |

To combine channels, put the sections and the users of several guides in the same file: one `keryx { … }` section,
with one `users { … }` section inside. The [configuration reference](../configuration.md) lists every setting, and
`keryx.sample.conf` shows most of them in one file.

## 3. Check the configuration

```
java -jar keryx.jar --check-config keryx.conf
```

Keryx lists every error, or prints who may write to whom and `configuration ok`. The check does not connect to any
channel, so it cannot tell whether a bot token or a password is right.

## 4. Run Keryx

```
java -jar keryx.jar keryx.conf
```

The log goes to standard error, and has a line such as `keryx started: http on 127.0.0.1:8080`. Before it,
Java warns about `java.lang.System::load` and `sun.misc.Unsafe`: you can ignore these warnings. Stop Keryx with
Ctrl+C: it finishes cleanly, and continues pending deliveries at the next start.

| Exit code | Meaning                                  |
|-----------|------------------------------------------|
| 0         | Success                                  |
| 2         | An error in the configuration or secrets |
| 64        | Wrong command-line arguments             |

## Create a token

A user with the channel `mcp` or `api` needs a token: a long random text that the program sends with each request.
The configuration holds only its SHA-256, from which nobody can work out the token.

On Linux:

```
token=$(openssl rand -base64 32)
echo "$token"
printf '%s' "$token" | sha256sum
```

On macOS, use `shasum -a 256` in place of `sha256sum`. On Windows, in PowerShell:

```
$bytes = New-Object byte[] 32
[Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$token = [Convert]::ToBase64String($bytes)
$hash = [Security.Cryptography.SHA256]::Create().ComputeHash([Text.Encoding]::UTF8.GetBytes($token))
$token
-join ($hash | ForEach-Object { $_.ToString("x2") })
```

The first line of the output is the token: give it to the program, and keep it secret. The second, 64 characters
long, is its SHA-256: put it in the user's `token-sha256`. Give each user a token of its own.

## Update Keryx

1. Stop Keryx.
2. Copy `keryx.db` to a safe place. A new version can change the database's format, and an older Keryx then refuses
   to open it.
3. Replace `keryx.jar`, check the configuration and start Keryx again.
