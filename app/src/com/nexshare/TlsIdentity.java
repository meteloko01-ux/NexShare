package com.nexshare;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * Per-install TLS identity for the local NexShare HTTPS listener.
 *
 * The private key is created once and kept in the app-private files directory.
 * It is never packaged in the APK or shared between installations.
 */
public final class TlsIdentity {
    private static final Object LOCK = new Object();
    private static final String PREFS = "nexshare_tls";
    private static final String PASSWORD_KEY = "keystorePassword";
    private static final String ALIAS = "nexshare";
    private static final String STORE_FILE = "nexshare-local.p12";
    private static final SecureRandom RANDOM = new SecureRandom();

    private static Identity cached;

    private TlsIdentity() { }

    public static SSLContext createSslContext(Context context) throws Exception {
        Identity identity = identity(context);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(
            KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(identity.store, identity.password);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, RANDOM);
        return ssl;
    }

    /** Returns this installation's self-signed certificate as PEM for client trust setup. */
    public static byte[] certificatePem(Context context) throws IOException {
        try {
            byte[] der = identity(context).certificate.getEncoded();
            String encoded = Base64.encodeToString(der, Base64.NO_WRAP);
            StringBuilder pem = new StringBuilder(encoded.length() + 96);
            pem.append("-----BEGIN CERTIFICATE-----\n");
            for (int i = 0; i < encoded.length(); i += 64) {
                pem.append(encoded, i, Math.min(i + 64, encoded.length())).append('\n');
            }
            pem.append("-----END CERTIFICATE-----\n");
            return pem.toString().getBytes(StandardCharsets.US_ASCII);
        } catch (Exception e) {
            throw new IOException("não foi possível obter o certificado HTTPS", e);
        }
    }

    private static Identity identity(Context context) throws Exception {
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            if (cached != null) return cached;

            File dir = new File(app.getFilesDir(), "tls");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("não foi possível criar o armazenamento TLS privado");
            }
            File storeFile = new File(dir, STORE_FILE);
            SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String password = prefs.getString(PASSWORD_KEY, null);

            if (storeFile.isFile() && password != null && !password.isEmpty()) {
                try {
                    cached = loadExisting(storeFile, password);
                    if (cached != null) return cached;
                } catch (Exception ignored) {
                    // A partial or invalid store is replaced with a new local identity.
                }
            }

            Identity fresh = createIdentity();
            String newPassword = randomPassword();
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, newPassword.toCharArray());
            store.setKeyEntry(ALIAS, fresh.privateKey, newPassword.toCharArray(),
                new Certificate[]{fresh.certificate});

            File tmp = new File(dir, STORE_FILE + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                store.store(out, newPassword.toCharArray());
                out.flush();
                out.getFD().sync();
            }
            if (storeFile.exists() && !storeFile.delete()) {
                tmp.delete();
                throw new IOException("não foi possível substituir o certificado HTTPS anterior");
            }
            if (!tmp.renameTo(storeFile)) {
                tmp.delete();
                throw new IOException("não foi possível salvar a identidade HTTPS privada");
            }
            if (!prefs.edit().putString(PASSWORD_KEY, newPassword).commit()) {
                storeFile.delete();
                throw new IOException("não foi possível salvar a senha local do certificado");
            }

            cached = new Identity(store, newPassword.toCharArray(), fresh.certificate,
                fresh.privateKey);
            return cached;
        }
    }

    private static Identity loadExisting(File file, String password) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(file)) {
            store.load(in, password.toCharArray());
        }
        Key key = store.getKey(ALIAS, password.toCharArray());
        Certificate cert = store.getCertificate(ALIAS);
        if (!(key instanceof PrivateKey) || !(cert instanceof X509Certificate)) return null;
        X509Certificate x509 = (X509Certificate) cert;
        x509.checkValidity();
        x509.verify(x509.getPublicKey());
        return new Identity(store, password.toCharArray(), x509, (PrivateKey) key);
    }

    private static Identity createIdentity() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048, RANDOM);
        KeyPair pair = generator.generateKeyPair();
        X509Certificate cert = selfSignedCertificate(pair);
        cert.checkValidity();
        cert.verify(pair.getPublic());
        return new Identity(null, null, cert, pair.getPrivate());
    }

    private static X509Certificate selfSignedCertificate(KeyPair pair) throws Exception {
        long now = System.currentTimeMillis();
        Date notBefore = new Date(now - 60L * 60L * 1000L);
        Date notAfter = new Date(now + 5L * 365L * 24L * 60L * 60L * 1000L);
        SimpleDateFormat time = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        time.setTimeZone(TimeZone.getTimeZone("UTC"));

        byte[] algorithm = sequence(oid("1.2.840.113549.1.1.11"), der(0x05, new byte[0]));
        byte[] name = sequence(set(sequence(
            oid("2.5.4.3"), utf8("nexshare.local"))));

        List<byte[]> generalNames = new ArrayList<>();
        generalNames.add(der(0x82, ascii("nexshare.local")));
        generalNames.add(der(0x82, ascii("localhost")));
        generalNames.add(der(0x87, new byte[]{127, 0, 0, 1}));
        try {
            Inet4Address lan = MdnsResponder.lanAddress();
            if (lan != null && !lan.isLoopbackAddress()) {
                byte[] address = lan.getAddress();
                if (address.length == 4) generalNames.add(der(0x87, address));
            }
        } catch (Throwable ignored) { }

        byte[] subjectAltName = extension("2.5.29.17", false,
            sequence(generalNames.toArray(new byte[0][])));
        // This is a local trust anchor installed explicitly by the user when HTTPS
        // WebDAV is needed; it is not a public CA and contains no shared private key.
        byte[] basicConstraints = extension("2.5.29.19", true,
            sequence(der(0x01, new byte[]{(byte) 0xff})));
        byte[] keyUsage = extension("2.5.29.15", true,
            der(0x03, new byte[]{1, (byte) 0xa6}));
        byte[] extendedKeyUsage = extension("2.5.29.37", false,
            sequence(oid("1.3.6.1.5.5.7.3.1")));
        byte[] extensions = der(0xa3,
            sequence(subjectAltName, basicConstraints, keyUsage, extendedKeyUsage));

        BigInteger serial = new BigInteger(159, RANDOM).add(BigInteger.ONE);
        byte[] validity = sequence(
            der(0x17, ascii(time.format(notBefore))),
            der(0x17, ascii(time.format(notAfter))));
        byte[] tbs = sequence(
            der(0xa0, integer(BigInteger.valueOf(2))),
            integer(serial),
            algorithm,
            name,
            validity,
            name,
            pair.getPublic().getEncoded(),
            extensions);

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(pair.getPrivate(), RANDOM);
        signer.update(tbs);
        byte[] signed = sequence(tbs, algorithm, bitString(signer.sign()));

        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        return (X509Certificate) factory.generateCertificate(
            new ByteArrayInputStream(signed));
    }

    private static byte[] extension(String id, boolean critical, byte[] value) {
        if (critical) return sequence(oid(id), der(0x01, new byte[]{(byte) 0xff}), octet(value));
        return sequence(oid(id), octet(value));
    }

    private static byte[] nameValue(String value) {
        return sequence(oid("2.5.4.3"), utf8(value));
    }

    private static byte[] sequence(byte[]... values) {
        return der(0x30, concat(values));
    }

    private static byte[] set(byte[] value) {
        return der(0x31, value);
    }

    private static byte[] integer(BigInteger value) {
        return der(0x02, value.toByteArray());
    }

    private static byte[] utf8(String value) {
        return der(0x0c, value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] octet(byte[] value) {
        return der(0x04, value);
    }

    private static byte[] bitString(byte[] value) {
        return der(0x03, concat(new byte[]{0}, value));
    }

    private static byte[] oid(String value) {
        String[] parts = value.split("\\.");
        if (parts.length < 2) throw new IllegalArgumentException("OID inválido");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long first = Long.parseLong(parts[0]);
        long second = Long.parseLong(parts[1]);
        writeBase128(out, first * 40L + second);
        for (int i = 2; i < parts.length; i++) {
            writeBase128(out, Long.parseLong(parts[i]));
        }
        return der(0x06, out.toByteArray());
    }

    private static void writeBase128(ByteArrayOutputStream out, long value) {
        if (value < 0) throw new IllegalArgumentException("OID inválido");
        byte[] buffer = new byte[10];
        int count = 0;
        do {
            buffer[count++] = (byte) (value & 0x7f);
            value >>>= 7;
        } while (value != 0);
        for (int i = count - 1; i >= 0; i--) {
            int b = buffer[i] & 0x7f;
            if (i != 0) b |= 0x80;
            out.write(b);
        }
    }

    private static byte[] der(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(value.length + 8);
        out.write(tag);
        int length = value.length;
        if (length < 128) {
            out.write(length);
        } else {
            int bytes = 0;
            int n = length;
            while (n > 0) {
                bytes++;
                n >>>= 8;
            }
            out.write(0x80 | bytes);
            for (int i = bytes - 1; i >= 0; i--) out.write((length >>> (i * 8)) & 0xff);
        }
        out.write(value, 0, value.length);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] value : values) {
            if (value != null) out.write(value, 0, value.length);
        }
        return out.toByteArray();
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static String randomPassword() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >>> 4) & 0xf, 16));
            out.append(Character.forDigit(b & 0xf, 16));
        }
        return out.toString();
    }

    private static final class Identity {
        final KeyStore store;
        final char[] password;
        final X509Certificate certificate;
        final PrivateKey privateKey;

        Identity(KeyStore store, char[] password, X509Certificate certificate,
                 PrivateKey privateKey) {
            this.store = store;
            this.password = password;
            this.certificate = certificate;
            this.privateKey = privateKey;
        }
    }
}
