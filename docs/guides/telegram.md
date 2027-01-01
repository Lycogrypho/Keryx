# Set up Telegram

This guide lets a person send and receive Keryx's messages on Telegram, through a bot of your own. You need a
Telegram account, and Keryx's jar in a folder: see [Install and run Keryx](install.md).

## 1. Create the bot

1. In Telegram, open a chat with [@BotFather](https://t.me/BotFather) and send `/newbot`.
2. Choose a name, and a username that ends in `bot`. BotFather answers with the bot's token.
3. Create `secrets.conf` beside `keryx.jar`, with the token:
   ```
   telegram-bot-token = "123456789:the-token-from-BotFather"
   ```
4. On Linux and macOS, run `chmod 600 secrets.conf`.

Whoever has the token controls the bot. If it leaks, revoke it in BotFather with `/revoke`.

## 2. Write the configuration

Create `keryx.conf` in the same folder. You do not know the numeric Telegram ID yet, so write `1` for now:

```hocon
keryx {
  telegram { bot-token-secret = "telegram-bot-token" }
  access.default = ["*"]
  users {
    anna { channels = ["telegram:1"] }
  }
}
```

## 3. Find the Telegram ID

1. Start Keryx: `java -jar keryx.jar keryx.conf`.
2. In Telegram, open a chat with the bot and press **Start**. Keryx does not answer, because it does not know you.
3. Find this line in Keryx's log. The number is your ID:
   ```
   ignored: telegram: stranger 123456789
   ```
4. Stop Keryx, put the number in `keryx.conf`, as `"telegram:123456789"`, and start Keryx again.

Each person must press **Start** once: a bot cannot write first to somebody who never wrote to it.

## 4. Try it

Send `/who` to the bot: it lists the users you may write to. Then send yourself a message:

```
/to anna Hello
```

The message arrives with its short ID and its sender, and then a status says that it was delivered.
[Chat commands](../chat-commands.md) lists all you can do.

## If it does not work

| What you see                                | What to do                                                     |
|---------------------------------------------|----------------------------------------------------------------|
| The bot does not answer, and the log has a `stranger` line | Put the ID of that line in `keryx.conf`, and restart Keryx. |
| The bot does not answer, and the log has nothing | Write in a private chat with the bot, not in a group. Check that Keryx is running. |
| The log says `telegram poll failed`         | Read the reason after it. `Unauthorized` means a wrong token; `Conflict` means that another program uses the same bot. |
