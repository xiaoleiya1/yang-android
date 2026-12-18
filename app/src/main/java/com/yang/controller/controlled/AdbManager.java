package com.yang.controller.controlled;

import android.content.Context;
import android.os.Build;
import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.spec.PKCS8EncodedKeySpec;

/** ADB client identity + connection (libadb-android). Kept in its
 *  own file so AdbMode can catch Throwable around first use: if the
 *  native SPAKE2/Conscrypt libraries ever fail to load on a future
 *  Android, ADB mode reports an error instead of crashing the app
 *  (the failure mode that killed the old standalone client).
 *
 *  The RSA key + self-signed cert live in app-private storage
 *  (allowBackup=false); adbd remembers the public key after the
 *  one-time wireless-debugging pairing. The cert is hand-encoded
 *  by AdbCert, no sun.security anywhere. */
final class AdbManager extends AbsAdbConnectionManager {
    private final PrivateKey privateKey;
    private final Certificate certificate;

    AdbManager(Context context) throws Exception {
        setApi(Build.VERSION.SDK_INT);
        setHostAddress("127.0.0.1");
        File dir = context.getFilesDir();
        File keyFile = new File(dir, "adb_private.pk8");
        File certFile = new File(dir, "adb_cert.der");
        PrivateKey loadedKey = null;
        Certificate loadedCert = null;
        try {
            if (keyFile.isFile() && certFile.isFile()) {
                byte[] keyBytes = readAll(keyFile);
                loadedKey = KeyFactory.getInstance("RSA").generatePrivate(
                        new PKCS8EncodedKeySpec(keyBytes));
                loadedCert = AdbCert.parse(readAll(certFile));
            }
        } catch (Throwable corrupt) {
            // Fall through and mint a fresh identity; the user just
            // pairs once more.
            loadedKey = null;
            loadedCert = null;
        }
        if (loadedKey == null || loadedCert == null) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keyPair = generator.generateKeyPair();
            byte[] certDer = AdbCert.selfSignedDer(keyPair);
            writeAll(keyFile, keyPair.getPrivate().getEncoded());
            writeAll(certFile, certDer);
            loadedKey = keyPair.getPrivate();
            loadedCert = AdbCert.parse(certDer);
        }
        privateKey = loadedKey;
        certificate = loadedCert;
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
        return "YANG";
    }

    private static byte[] readAll(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[(int) file.length()];
            int offset = 0;
            while (offset < data.length) {
                int read = in.read(data, offset, data.length - offset);
                if (read < 0) break;
                offset += read;
            }
            return data;
        }
    }

    private static void writeAll(File file, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        }
    }
}
