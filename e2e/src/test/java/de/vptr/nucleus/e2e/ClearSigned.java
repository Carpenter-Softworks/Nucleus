package de.vptr.nucleus.e2e;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;

/**
 * A new OpenPGP key that signs texts in clear, as the {@code InRelease} of an apt archive is signed: a version 4 RSA
 * key with a self-signed user ID, and version 4 signatures with SHA-256 (RFC 4880), made with the JDK alone. apt's own
 * {@code sqv} is what checks them.
 */
final class ClearSigned {

    private static final int SIGNATURE_PACKET = 2;
    private static final int PUBLIC_KEY_PACKET = 6;
    private static final int USER_ID_PACKET = 13;

    private static final int TEXT_SIGNATURE = 0x01;
    private static final int CERTIFICATION_SIGNATURE = 0x13;

    private static final int CREATION_TIME = 2;
    private static final int ISSUER = 16;
    private static final int KEY_FLAGS = 27;
    private static final int ISSUER_FINGERPRINT = 33;

    private static final byte VERSION = 4;
    private static final byte RSA = 1;
    private static final byte SHA256 = 8;
    /** The key may certify and sign. */
    private static final byte CERTIFY_AND_SIGN = 3;

    private final KeyPair pair;
    /** Before now, so that no clock of a container finds the key or a signature in the future. */
    private final long created = Instant.now().minus(Duration.ofHours(1)).getEpochSecond();
    private final byte[] publicKey;
    private final byte[] fingerprint;

    ClearSigned() throws GeneralSecurityException {
        final var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072);
        this.pair = generator.generateKeyPair();
        final var key = (RSAPublicKey) this.pair.getPublic();
        this.publicKey = join(new byte[] { VERSION }, number(this.created, 4), new byte[] { RSA },
                integer(key.getModulus()), integer(key.getPublicExponent()));
        this.fingerprint = MessageDigest.getInstance("SHA-1").digest(this.hashedKey());
    }

    /** Returns the public key with its user ID, in binary form, as a {@code Signed-By} file holds it. */
    byte[] certificate() throws GeneralSecurityException {
        final var user = "nucleus e2e <e2e@example.invalid>".getBytes(UTF_8);
        final var certified = join(this.hashedKey(), new byte[] { (byte) 0xB4 }, number(user.length, 4), user);
        return join(packet(PUBLIC_KEY_PACKET, this.publicKey), packet(USER_ID_PACKET, user), this
                .signature(CERTIFICATION_SIGNATURE, certified, subpacket(KEY_FLAGS, new byte[] { CERTIFY_AND_SIGN })));
    }

    /**
     * Returns the text as a clearsigned message. No line of it may start with a hyphen or end in white space, since
     * neither is escaped nor cut here.
     */
    String sign(final String text) throws GeneralSecurityException {
        final var body = text.stripTrailing();
        final var signature = this.signature(TEXT_SIGNATURE, body.replace("\n", "\r\n").getBytes(UTF_8));
        return "-----BEGIN PGP SIGNED MESSAGE-----\nHash: SHA256\n\n" + body + "\n-----BEGIN PGP SIGNATURE-----\n\n"
                + Base64.getMimeEncoder(64, new byte[] { '\n' }).encodeToString(signature)
                + "\n-----END PGP SIGNATURE-----\n";
    }

    /** The key as it is hashed for its fingerprint and its certification. */
    private byte[] hashedKey() {
        return join(new byte[] { (byte) 0x99 }, number(this.publicKey.length, 2), this.publicKey);
    }

    private byte[] signature(final int type, final byte[] content, final byte[]... subpackets)
            throws GeneralSecurityException {
        final var hashed = join(subpacket(CREATION_TIME, number(this.created, 4)),
                subpacket(ISSUER_FINGERPRINT, join(new byte[] { VERSION }, this.fingerprint)), join(subpackets));
        final var head = join(new byte[] { VERSION, (byte) type, RSA, SHA256 }, number(hashed.length, 2), hashed);
        final var signed = join(content, head, new byte[] { VERSION, (byte) 0xFF }, number(head.length, 4));
        final var signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(this.pair.getPrivate());
        signer.update(signed);
        final var digest = MessageDigest.getInstance("SHA-256").digest(signed);
        // The key's ID is the end of its fingerprint.
        final var unhashed = subpacket(ISSUER, Arrays.copyOfRange(this.fingerprint, 12, 20));
        return packet(SIGNATURE_PACKET, join(head, number(unhashed.length, 2), unhashed, Arrays.copyOf(digest, 2),
                integer(new BigInteger(1, signer.sign()))));
    }

    /** A packet in the new format, with a length of four bytes. */
    private static byte[] packet(final int tag, final byte[] body) {
        return join(new byte[] { (byte) (0xC0 | tag), (byte) 0xFF }, number(body.length, 4), body);
    }

    /** A signature subpacket whose data is shorter than 191 bytes. */
    private static byte[] subpacket(final int type, final byte[] data) {
        return join(new byte[] { (byte) (data.length + 1), (byte) type }, data);
    }

    /** A positive number in OpenPGP's form: its length in bits, then its bytes without a leading zero. */
    private static byte[] integer(final BigInteger value) {
        final var bytes = value.toByteArray();
        final var sign = bytes[0] == 0 && bytes.length > 1 ? 1 : 0;
        return join(number(value.bitLength(), 2), Arrays.copyOfRange(bytes, sign, bytes.length));
    }

    /** The number in so many bytes, the highest first. */
    private static byte[] number(final long value, final int length) {
        final var bytes = new byte[length];
        for (var i = 0; i < length; i++) {
            bytes[i] = (byte) (value >>> (8 * (length - 1 - i)));
        }
        return bytes;
    }

    private static byte[] join(final byte[]... parts) {
        final var joined = new ByteArrayOutputStream();
        for (final var part : parts) {
            joined.writeBytes(part);
        }
        return joined.toByteArray();
    }
}
