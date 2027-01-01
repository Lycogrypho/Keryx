# Serve other machines over HTTPS

This guide lets programs on other machines reach Keryx's MCP endpoint and web API. By default only programs on the same
machine can. On any other address Keryx requires HTTPS, because tokens and messages would otherwise cross the
network in clear.

Telegram, XMPP and webhooks do not need this: there Keryx makes the connection.

## 1. Create a certificate

Create a key and a self-signed certificate with the JDK's `keytool`. Name every address the clients use, in place of
`my-host` and `192.168.1.10`. `keytool` asks for a password.

```
keytool -genkeypair -alias keryx -keyalg EC -validity 825 -dname CN=keryx -ext "SAN=dns:my-host,ip:192.168.1.10" -storetype PKCS12 -keystore keryx.p12
```

Put the password in `secrets.conf`:

```
keystore-password = "the-password"
```

## 2. Configure Keryx

Add this to `keryx.conf`, inside `keryx { … }`, and restart Keryx:

```hocon
http {
  host = "0.0.0.0"
  port = 8443
  tls { keystore = "keryx.p12", password-secret = "keystore-password" }
}
```

The log says `keryx started: https on 0.0.0.0:8443`. If a firewall runs on the machine, open the port in it.

## 3. Connect the clients

Export the certificate and give it to the clients, which must trust it. The keystore `keryx.p12` holds the private
key: never copy it to a client.

```
keytool -exportcert -rfc -alias keryx -keystore keryx.p12 -file keryx.pem
```

| Client                                    | How it trusts the certificate                                   |
|-------------------------------------------|-----------------------------------------------------------------|
| Claude Code and other Node.js programs    | The environment variable `NODE_EXTRA_CA_CERTS=<path to keryx.pem>` |
| `curl`                                    | The option `--cacert keryx.pem`                                 |

The addresses are now `https://my-host:8443/mcp` and `https://my-host:8443/api/v1`.

## Without a certificate of Keryx's own

You can keep Keryx on `127.0.0.1` behind a reverse proxy on the same machine that adds TLS. Every request then comes
from the proxy's address, so the [limits per IP address](../configuration.md#limits) count all clients together.

`http.allow-plaintext = true` lets Keryx serve other machines without TLS. Use it only on a network where nobody can
listen.
