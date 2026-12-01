package local.tiertoggle;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERNull;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.TBSCertificate;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbPairingRequiredException;
import io.github.muntashirakon.adb.AdbStream;
import io.github.muntashirakon.adb.android.AdbMdns;

/**
 * The app's own ADB client. It talks to this phone's Wireless debugging service over the
 * loopback address, so no helper app is needed. The key that the phone learns to trust
 * during pairing is created on first use and kept in the app's private storage.
 */
final class AdbLink extends AbsAdbConnectionManager {

    enum Status {
        CONNECTED,      // commands can be run
        DEBUGGING_OFF,  // Wireless debugging is switched off
        NOT_FOUND,      // Wireless debugging is on but its port was not announced in time
        NEEDS_PAIRING,  // the phone does not trust this app's key (never paired, or pairing removed)
        FAILED          // any other connection failure
    }

    private static final String HOST = "127.0.0.1";
    private static final String PREFS = "link";
    private static final String KEY_PAIRED = "paired";
    private static final long FIND_PORT_MS = 6000;
    private static final long SH_TIMEOUT_MS = 12000;
    private static final String END = "<<tier-toggle-end>>";

    private static AdbLink instance;

    static synchronized AdbLink get(Context c) throws Exception {
        if (instance == null) instance = new AdbLink(c.getApplicationContext());
        return instance;
    }

    private final Context app;
    private final PrivateKey privateKey;
    private final Certificate certificate;
    private volatile String lastFailure = "";

    private AdbLink(Context app) throws Exception {
        this.app = app;
        setApi(Build.VERSION.SDK_INT);
        setHostAddress(HOST);
        setTimeout(8, TimeUnit.SECONDS);

        File keyFile = new File(app.getFilesDir(), "adb_key.pk8");
        File certFile = new File(app.getFilesDir(), "adb_cert.der");
        byte[] keyBytes, certBytes;
        if (keyFile.exists() && certFile.exists()) {
            keyBytes = Files.readAllBytes(keyFile.toPath());
            certBytes = Files.readAllBytes(certFile.toPath());
        } else {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            keyBytes = pair.getPrivate().getEncoded();
            certBytes = selfSigned(pair);
            // A new key is unknown to the phone, whatever an old flag says.
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_PAIRED).commit();
            write(certFile, certBytes);
            write(keyFile, keyBytes);
        }
        privateKey = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(keyBytes));
        certificate = CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(certBytes));
    }

    private static void write(File f, byte[] data) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
            out.getFD().sync();
        }
    }

    /** The phone checks only the public key inside the certificate; the other fields are filler. */
    private static byte[] selfSigned(KeyPair pair) throws Exception {
        X500Name name = new X500Name("CN=Tier Toggle");
        AlgorithmIdentifier algorithm = new AlgorithmIdentifier(PKCSObjectIdentifiers.sha256WithRSAEncryption, DERNull.INSTANCE);
        long now = System.currentTimeMillis();
        long day = 86_400_000L;

        V3TBSCertificateGenerator body = new V3TBSCertificateGenerator();
        body.setSerialNumber(new ASN1Integer(BigInteger.valueOf(now)));
        body.setSignature(algorithm);
        body.setIssuer(name);
        body.setSubject(name);
        body.setStartDate(new Time(new Date(now - day)));
        body.setEndDate(new Time(new Date(now + 30 * 365 * day)));
        body.setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(pair.getPublic().getEncoded()));
        TBSCertificate tbs = body.generateTBSCertificate();

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(pair.getPrivate());
        signer.update(tbs.getEncoded("DER"));

        ASN1EncodableVector parts = new ASN1EncodableVector();
        parts.add(tbs);
        parts.add(algorithm);
        parts.add(new DERBitString(signer.sign()));
        return new DERSequence(parts).getEncoded("DER");
    }

    @Override
    protected PrivateKey getPrivateKey() {
        return privateKey;
    }

    @Override
    protected Certificate getCertificate() {
        return certificate;
    }

    @Override
    protected String getDeviceName() {
        return "Tier Toggle";
    }

    // ------------------------------------------------------------ state

    /** True once a pairing code has been accepted for the current key. */
    boolean paired() {
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PAIRED, false);
    }

    private void setPaired(boolean paired) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_PAIRED, paired).commit();
    }

    static boolean wirelessDebuggingOn(Context c) {
        return Settings.Global.getInt(c.getContentResolver(), "adb_wifi_enabled", 0) == 1;
    }

    /** Technical reason for the last FAILED status, for the details line. */
    String lastFailure() {
        return lastFailure;
    }

    // ------------------------------------------------------------ ports

    /**
     * Wireless debugging uses a new random port each time; the phone announces it on the
     * local network. Waits until the announcement for this phone arrives.
     *
     * @return the port, or -1 when nothing was announced in time
     */
    static int findPort(Context c, String serviceType, long timeoutMs) throws InterruptedException {
        AtomicInteger found = new AtomicInteger(-1);
        CountDownLatch latch = new CountDownLatch(1);
        AdbMdns search = new AdbMdns(c, serviceType, (host, port) -> {
            if (host != null && port > 0) {
                found.set(port);
                latch.countDown();
            }
        });
        search.start();
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } finally {
            search.stop();
        }
        return found.get();
    }

    // ------------------------------------------------------------ pairing and connection

    /** Sends the six-digit code to the open pairing box. Throws when the phone rejects it. */
    void pairWith(int port, String code) throws Exception {
        pair(HOST, port, code);
        setPaired(true);
    }

    /** Connects when needed. Never throws; the status says what is missing. */
    Status ensureConnected() {
        if (isConnected()) return Status.CONNECTED;
        if (!wirelessDebuggingOn(app)) return Status.DEBUGGING_OFF;
        try {
            int port = findPort(app, AdbMdns.SERVICE_TYPE_TLS_CONNECT, FIND_PORT_MS);
            if (port <= 0) return Status.NOT_FOUND;
            try {
                disconnect();
            } catch (Throwable ignored) {
            }
            connect(HOST, port);
            if (isConnected()) return Status.CONNECTED;
            lastFailure = "the phone did not finish the connection";
            return Status.FAILED;
        } catch (AdbPairingRequiredException e) {
            setPaired(false);
            return Status.NEEDS_PAIRING;
        } catch (Throwable t) {
            lastFailure = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
            return Status.FAILED;
        }
    }

    /**
     * Runs one shell command as the phone's shell user and returns everything it printed.
     *
     * The library's blocking read can wait forever when the phone sends the last output and
     * the "finished" signal close together (seen on the phone, 2026-12-01). So this never
     * blocks in the library: the command prints an end marker, and the loop only takes data
     * that has already arrived, with a time limit.
     */
    String sh(String cmd) throws Exception {
        // A new line, not ";", so a command that ends in "&" stays valid.
        AdbStream stream = openStream("shell:" + cmd + "\necho '" + END + "'");
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            long deadline = SystemClock.elapsedRealtime() + SH_TIMEOUT_MS;
            while (true) {
                String text = out.toString("UTF-8");
                int end = text.lastIndexOf(END);
                if (end >= 0) return text.substring(0, end).replace("\r", "").trim();

                int waiting;
                try {
                    waiting = stream.available();
                } catch (IOException closed) {
                    throw new IOException("the connection closed before the command finished");
                }
                if (waiting > 0) {
                    int n = stream.read(buffer, 0, Math.min(waiting, buffer.length));
                    if (n > 0) out.write(buffer, 0, n);
                    continue;
                }
                if (SystemClock.elapsedRealtime() > deadline) {
                    throw new IOException("the phone did not answer in time");
                }
                Thread.sleep(10);
            }
        } finally {
            try {
                stream.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
