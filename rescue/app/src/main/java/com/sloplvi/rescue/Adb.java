package com.sloplvi.rescue;

import android.content.Context;
import android.os.Build;

import androidx.annotation.NonNull;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Date;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbStream;

/** This app's own adb identity (an RSA key and certificate, kept in its private storage) and the connection. */
public final class Adb extends AbsAdbConnectionManager {
    private static Adb instance;

    public static synchronized Adb get(@NonNull Context ctx) throws Exception {
        if (instance == null) instance = new Adb(ctx.getApplicationContext());
        return instance;
    }

    private final PrivateKey key;
    private final Certificate cert;

    private Adb(Context ctx) throws Exception {
        setApi(Build.VERSION.SDK_INT);
        File keyFile = new File(ctx.getFilesDir(), "adb.key");
        File certFile = new File(ctx.getFilesDir(), "adb.crt");
        if (keyFile.exists() && certFile.exists()) {
            key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(keyFile.toPath())));
            try (InputStream in = new ByteArrayInputStream(Files.readAllBytes(certFile.toPath()))) {
                cert = CertificateFactory.getInstance("X.509").generateCertificate(in);
            }
            return;
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        X500Name name = new X500Name("CN=BleedSeed Rescue");
        Date from = new Date(System.currentTimeMillis() - 86_400_000L);
        Date to = new Date(System.currentTimeMillis() + 3650L * 86_400_000L);
        X509v3CertificateBuilder b = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(System.currentTimeMillis()), from, to, name, kp.getPublic());
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(kp.getPrivate());
        cert = new JcaX509CertificateConverter().getCertificate(b.build(signer));
        key = kp.getPrivate();
        Files.write(keyFile.toPath(), key.getEncoded());
        Files.write(certFile.toPath(), cert.getEncoded());
    }

    @NonNull @Override protected PrivateKey getPrivateKey() { return key; }
    @NonNull @Override protected Certificate getCertificate() { return cert; }
    @NonNull @Override protected String getDeviceName() { return "BleedSeed Rescue"; }

    /** Runs a shell command over adb and returns everything it printed. */
    public String shell(String command) throws Exception {
        try (AdbStream s = openStream("shell:" + command); InputStream in = s.openInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }
}
