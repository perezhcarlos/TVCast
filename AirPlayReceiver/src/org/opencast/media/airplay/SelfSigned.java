package org.opencast.media.airplay;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * This device's own certificate. Browsers allow screen capture on https pages only, and nobody
 * issues certificates for a TV at home, so the browser shows a warning once.
 */
final class SelfSigned {
    private static final byte[] SHA256_RSA = {0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86,
            (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b, 0x05, 0x00};

    private SelfSigned() {
    }

    static SSLContext context(File file) throws Exception {
        byte[][] saved = read(file);
        if (saved == null) {
            saved = create();
            write(file, saved);
        }
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(saved[0]));
        Certificate cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(saved[1]));
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        char[] none = new char[0];
        ks.setKeyEntry("opencast", key, none, new Certificate[]{cert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, none);
        SSLContext c = SSLContext.getInstance("TLSv1.2");
        c.init(kmf.getKeyManagers(), null, null);
        return c;
    }

    /** {PKCS#8 key, DER certificate} */
    private static byte[][] create() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair pair = g.generateKeyPair();
        byte[] serial = new byte[8];
        new java.security.SecureRandom().nextBytes(serial);
        serial[0] = (byte) (serial[0] & 0x7f | 0x40);
        byte[] name = der(0x30, der(0x31, der(0x30,
                new byte[]{0x06, 0x03, 0x55, 0x04, 0x03}, der(0x0c, "OpenCast".getBytes("UTF-8")))));
        byte[] altName = der(0x30, new byte[]{0x06, 0x03, 0x55, 0x1d, 0x11},
                der(0x04, der(0x30, der(0x82, "opencast.local".getBytes("UTF-8")))));
        byte[] body = der(0x30,
                der(0xa0, der(0x02, new byte[]{2})),                // version 3
                der(0x02, new BigInteger(serial).toByteArray()),
                SHA256_RSA,
                name,
                der(0x30, der(0x17, "200101000000Z".getBytes("UTF-8")), der(0x17, "491231235959Z".getBytes("UTF-8"))),
                name,
                pair.getPublic().getEncoded(),
                der(0xa3, der(0x30, altName)));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(pair.getPrivate());
        s.update(body);
        byte[] cert = der(0x30, body, SHA256_RSA, der(0x03, new byte[]{0}, s.sign()));
        return new byte[][]{pair.getPrivate().getEncoded(), cert};
    }

    private static byte[] der(int tag, byte[]... parts) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int n = 0;
        for (byte[] p : parts) n += p.length;
        b.write(tag);
        if (n < 128) {
            b.write(n);
        } else if (n < 256) {
            b.write(0x81);
            b.write(n);
        } else {
            b.write(0x82);
            b.write(n >> 8);
            b.write(n);
        }
        for (byte[] p : parts) b.write(p);
        return b.toByteArray();
    }

    private static byte[][] read(File f) {
        if (!f.exists()) return null;
        try {
            DataInputStream in = new DataInputStream(new FileInputStream(f));
            try {
                byte[][] r = new byte[2][];
                for (int i = 0; i < 2; i++) {
                    int n = in.readInt();
                    if (n < 1 || n > 10000) return null;
                    r[i] = new byte[n];
                    in.readFully(r[i]);
                }
                return r;
            } finally {
                in.close();
            }
        } catch (IOException e) {
            return null;                                            // damaged: a new one is made
        }
    }

    private static void write(File f, byte[][] d) throws IOException {
        File part = new File(f.getPath() + ".part");
        DataOutputStream out = new DataOutputStream(new FileOutputStream(part));
        try {
            for (byte[] x : d) {
                out.writeInt(x.length);
                out.write(x);
            }
        } finally {
            out.close();
        }
        if (!part.renameTo(f)) throw new IOException("cannot save the certificate");
    }
}
