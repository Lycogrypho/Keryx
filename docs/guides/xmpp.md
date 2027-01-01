# Set up XMPP

This guide lets a person send and receive Keryx's messages in an XMPP client. Keryx uses an XMPP account of its own.
You need Keryx's jar in a folder: see [Install and run Keryx](install.md).

## Encrypted chats do not work yet

Keryx cannot read messages encrypted with OMEMO or OpenPGP. It does not relay them, and tells the sender so. Many
clients turn OMEMO on by themselves in a new chat, so look at the chat's encryption setting first if Keryx refuses
your messages.

In a chat without OMEMO, TLS protects the messages on the network, but the XMPP servers on the way can read them.
If that is not acceptable to you, use servers you run yourself, or do not use this channel for now.

## 1. Create an account for Keryx

1. Create a new account on an XMPP server, for example `keryx@example.org`. Do not use your own: each user needs an
   address different from Keryx's. The server must offer TLS.
2. Log in to the new account with an ordinary XMPP client, and exchange a message with your own account. If this
   fails, correct it before you go on: Keryx needs the same address and password to work.
3. Create `secrets.conf` beside `keryx.jar`, with the account's password:
   ```
   xmpp-password = "the-password"
   ```
   Write `\\` for a backslash in the password, and `\"` for a double quote.
4. On Linux and macOS, run `chmod 600 secrets.conf`.

## 2. Write the configuration

Create `keryx.conf` in the same folder, with Keryx's address and yours:

```hocon
keryx {
  xmpp { jid = "keryx@example.org", password-secret = "xmpp-password" }
  access.default = ["*"]
  users {
    anna { channels = ["xmpp:anna@example.org"] }
  }
}
```

Keryx finds the server from the address. If your server's DNS does not allow that, name it:

```hocon
xmpp {
  jid = "keryx@example.org"
  password-secret = "xmpp-password"
  host = "chat.example.org"
  port = 5222
}
```

## 3. Try it

1. Start Keryx: `java -jar keryx.jar keryx.conf`. The log says `xmpp connected as keryx@example.org`.
2. In your client, add Keryx's address as a contact, open a chat with it and send `/who`. Keryx lists the users you
   may write to.
3. Send yourself a message:
   ```
   /to anna Hello
   ```

[Chat commands](../chat-commands.md) lists all you can do.

## If it does not work

| What you see                                       | What to do                                              |
|----------------------------------------------------|---------------------------------------------------------|
| The log says `the server refused the login`        | Check the address, and the password in `secrets.conf`, character by character. |
| The log says `xmpp cannot connect`                 | Read the reason after it. Check `host` and `port`, and that a firewall lets Keryx reach the server on port 5222. |
| The reason is about a certificate                  | The server's certificate is not one Java trusts. For a self-signed one, start Keryx with `java -Djavax.net.ssl.trustStore=<keystore with the certificate> -jar keryx.jar keryx.conf`. |
| Keryx says `I could not read your encrypted message` | See [above](#encrypted-chats-do-not-work-yet). |
| Keryx does not answer, and the log has a `stranger` line | The address in that line is not in `keryx.conf`. Add it to the user's channels, and restart Keryx. |
| Keryx says `delivered`, but nothing arrived        | `delivered` means that Keryx's own server took the message. If the recipient's server refuses it later, the log has a line with `came back`. |
