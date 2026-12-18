package com.yang.controller.controlled;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** Self-signed X.509 certificate for the ADB TLS identity, encoded
 *  by hand (DER). The previous attempt used the sun-security-android
 *  library, whose sun.security.* APIs are gone on Android 17 and
 *  crashed the app; this uses only java.security basics that exist
 *  on every Android version, so there is no provider to break. */
final class AdbCert {
    private AdbCert() {
    }

    /** DER bytes of a v1 self-signed cert for the given key pair,
     *  valid 10 years, CN=YANG, SHA256withRSA. */
    static byte[] selfSignedDer(KeyPair keyPair) throws Exception {
        byte[] algorithm = algorithmId();
        byte[] name = name("YANG");
        long now = System.currentTimeMillis();
        byte[] validity = sequence(concat(
                utcTime(new Date(now - 86400000L)),
                utcTime(new Date(now + 10L * 365 * 86400000L))));
        byte[] serial = tlv(0x02, new byte[]{0x01});
        // SubjectPublicKeyInfo is already DER from the platform.
        byte[] spki = keyPair.getPublic().getEncoded();
        byte[] tbs = sequence(concat(serial, algorithm, name,
                validity, name, spki));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(keyPair.getPrivate());
        signer.update(tbs);
        byte[] signature = signer.sign();
        byte[] bitString = tlv(0x03, concat(new byte[]{0}, signature));
        return sequence(concat(tbs, algorithm, bitString));
    }

    static Certificate parse(byte[] der) throws Exception {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        return factory.generateCertificate(new ByteArrayInputStream(der));
    }

    // ------------------------------------------------------------ DER bits

    private static byte[] algorithmId() {
        // sha256WithRSAEncryption 1.2.840.113549.1.1.11 + NULL params
        byte[] oid = tlv(0x06, new byte[]{
                0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7,
                0x0d, 0x01, 0x01, 0x0b});
        return sequence(concat(oid, tlv(0x05, new byte[0])));
    }

    private static byte[] name(String commonName) {
        // RDNSequence: one SET of SEQUENCE { OID 2.5.4.3, UTF8String }
        byte[] oid = tlv(0x06, new byte[]{0x55, 0x04, 0x03});
        byte[] value = tlv(0x0c,
                commonName.getBytes(StandardCharsets.UTF_8));
        return sequence(tlv(0x31, sequence(concat(oid, value))));
    }

    private static byte[] utcTime(Date date) {
        SimpleDateFormat format =
                new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x17, format.format(date)
                .getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] sequence(byte[] body) {
        return tlv(0x30, body);
    }

    private static byte[] tlv(int tag, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int length = body.length;
        if (length < 0x80) {
            out.write(length);
        } else if (length < 0x100) {
            out.write(0x81);
            out.write(length);
        } else {
            out.write(0x82);
            out.write(length >> 8);
            out.write(length);
        }
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }
}
