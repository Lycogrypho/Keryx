import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Shows what Keryx sends to a webhook, and whether its signature is valid. An example to try a webhook with and
 * to start from; it needs only a JDK, and listens to this machine alone.
 *
 * <p>Put the webhook's secret in the environment variable KERYX_WEBHOOK_SECRET, then run:
 *
 * <pre>java docs/examples/WebhookReceiver.java 9090</pre>
 */
public class WebhookReceiver {

    /** How old or how far ahead a call may be, in seconds: a captured call cannot be sent again later. */
    private static final long TOLERANCE = 300;

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 9090;
        String secret = System.getenv("KERYX_WEBHOOK_SECRET");
        if (secret == null || secret.isBlank()) {
            System.err.println("Set KERYX_WEBHOOK_SECRET to the webhook's secret.");
            System.exit(2);
        }
        byte[] key = Base64.getDecoder().decode(secret.startsWith("whsec_") ? secret.substring(6) : secret);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext("/", call -> {
            byte[] body = call.getRequestBody().readAllBytes();
            String id = call.getRequestHeaders().getFirst("webhook-id");
            String time = call.getRequestHeaders().getFirst("webhook-timestamp");
            String signature = call.getRequestHeaders().getFirst("webhook-signature");
            boolean valid = id != null && time != null && signature != null && isValid(key, id, time, body, signature);
            System.out.println((valid ? "valid signature:   " : "INVALID signature: ") + new String(body, StandardCharsets.UTF_8));
            // A real program stores the message, skips an ID it has already seen, and only then answers 2xx.
            call.sendResponseHeaders(valid ? 204 : 401, -1);
            call.close();
        });
        server.start();
        System.out.println("Waiting for Keryx at http://127.0.0.1:" + port + "/");
    }

    /** Whether a call is recent and signed with our key: the signature covers "id.timestamp.body". */
    private static boolean isValid(byte[] key, String id, String time, byte[] body, String signatures) {
        try {
            if (Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(time)) > TOLERANCE) return false;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update((id + "." + time + ".").getBytes(StandardCharsets.UTF_8));
            byte[] expected = ("v1," + Base64.getEncoder().encodeToString(mac.doFinal(body))).getBytes(StandardCharsets.UTF_8);
            // The header may hold several signatures, separated by spaces. The comparison takes constant time.
            for (String s : signatures.split(" "))
                if (MessageDigest.isEqual(expected, s.getBytes(StandardCharsets.UTF_8))) return true;
            return false;
        } catch (Exception e) {
            return false;
        }
    }
}
