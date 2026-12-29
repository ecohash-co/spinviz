import co.ecohash.sendspin.noise.*;
import java.util.Arrays;

/** Runs a full KKpsk2 handshake + transport round-trip ON the device. */
public class NoiseSmoke {
    public static void main(String[] a) throws Exception {
        byte[] psk = new byte[32];
        for (int i = 0; i < 32; i++) psk[i] = (byte) (i + 1);

        X25519Identity server = X25519Identity.Companion.generate(new java.security.SecureRandom());
        X25519Identity client = X25519Identity.Companion.generate(new java.security.SecureRandom());
        byte[] prologue = "client/init||server/init".getBytes("US-ASCII");

        // Server is the Noise initiator (Sendspin's rule), client the responder.
        NoiseKKpsk2 srv = NoiseKKpsk2.Companion.initiator(server, client.getPublicBytes(), prologue, psk, new java.security.SecureRandom());
        NoiseKKpsk2 cli = NoiseKKpsk2.Companion.responder(client, server.getPublicBytes(), prologue, new byte[32], new java.security.SecureRandom());

        byte[] m1 = srv.writeMessage1(new byte[0]);
        cli.readMessage1(m1);
        cli.mixPsk(psk);
        byte[] m2 = cli.writeMessage2(new byte[0]);
        srv.readMessage2(m2);

        byte[] h1 = srv.handshakeHash();
        byte[] h2 = cli.handshakeHash();
        System.out.println("handshake hash agree: " + Arrays.equals(h1, h2));

        NoiseTransport st = new NoiseTransport(srv, 1 << 24);
        NoiseTransport ct = new NoiseTransport(cli, 1 << 24);
        byte[] payload = "hello from the TV".getBytes("UTF-8");
        byte[] ct1 = st.encryptTyped(payload);
        System.out.println("transport round-trip: " + Arrays.equals(payload, ((NoiseTransport.Decrypted.Binary) ct.decryptFrame(ct1)).getData()));
        System.out.println("SMOKE_RESULT=" + (Arrays.equals(h1, h2) ? "PASS" : "FAIL"));
    }
}
