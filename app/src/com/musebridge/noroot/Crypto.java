package com.musebridge.noroot;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;
import javax.crypto.*;
import javax.crypto.spec.*;

/** Protocol v1 crypto.
 *  Pairing secret = HKDF-SHA256(ECDH P-256 shared X, salt = pairingId,
 *  info = "muse-bridge-v1", 32 bytes).
 *  SAS = first 4 bytes of HMAC-SHA256(secret,
 *  "sas:"+pairingId+":"+phonePub+":"+clientPub+":"+room+":"+scopesCsv)
 *  as a zero-padded 6-digit decimal (value mod 1,000,000).
 *  Command/result envelope encryption = AES-256-GCM with
 *  key = HKDF-SHA256(secret, salt = "muse-bridge-e2e", info = "aes256gcm"),
 *  12-byte random nonce prefixed to the ciphertext, and
 *  AAD = clientId+":"+ts+":"+nonce of the request envelope.
 *  The shared secret is never transmitted. */
public class Crypto {
  public static String b64url(byte[] b) {
    return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
  }
  public static byte[] unb64url(String s) {
    return Base64.decode(s, Base64.URL_SAFE | Base64.NO_WRAP);
  }
  public static String hex(byte[] b) {
    StringBuilder s = new StringBuilder();
    for (byte x : b) s.append(String.format("%02x", x));
    return s.toString();
  }
  public static byte[] sha256(byte[] b) {
    try { return MessageDigest.getInstance("SHA-256").digest(b); }
    catch (Exception e) { throw new RuntimeException(e); }
  }
  public static String sha256Hex(String s) {
    return hex(sha256(s.getBytes(StandardCharsets.UTF_8)));
  }
  public static byte[] hmac(byte[] key, byte[] data) {
    try {
      Mac m = Mac.getInstance("HmacSHA256");
      m.init(new SecretKeySpec(key, "HmacSHA256"));
      return m.doFinal(data);
    } catch (Exception e) { throw new RuntimeException(e); }
  }
  public static String hmacHex(byte[] key, String data) {
    return hex(hmac(key, data.getBytes(StandardCharsets.UTF_8)));
  }
  public static boolean constTimeEquals(String a, String b) {
    if (a == null || b == null) return false;
    return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),
        b.getBytes(StandardCharsets.UTF_8));
  }

  public static ECParameterSpec ecSpec() throws Exception {
    AlgorithmParameters ap = AlgorithmParameters.getInstance("EC");
    ap.init(new ECGenParameterSpec("secp256r1"));
    return ap.getParameterSpec(ECParameterSpec.class);
  }
  public static KeyPair genEc() throws Exception {
    KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
    g.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
    return g.generateKeyPair();
  }
  /** PKCS8 bytes of an EC private key (for Keystore-wrapped storage). */
  public static byte[] privBytes(PrivateKey k) { return k.getEncoded(); }
  public static PrivateKey privFromBytes(byte[] b) throws Exception {
    return KeyFactory.getInstance("EC")
        .generatePrivate(new PKCS8EncodedKeySpec(b));
  }
  /** Uncompressed point 0x04||X||Y, base64url. */
  public static String pubRaw(PublicKey k) {
    ECPoint w = ((ECPublicKey) k).getW();
    byte[] out = new byte[65];
    out[0] = 4;
    byte[] x = w.getAffineX().toByteArray(), y = w.getAffineY().toByteArray();
    System.arraycopy(x, Math.max(0, x.length - 32), out, 1 + Math.max(0, 32 - x.length),
        Math.min(32, x.length));
    System.arraycopy(y, Math.max(0, y.length - 32), out, 33 + Math.max(0, 32 - y.length),
        Math.min(32, y.length));
    return b64url(out);
  }
  public static PublicKey pubFromRaw(String s) throws Exception {
    byte[] r = unb64url(s);
    if (r.length != 65 || r[0] != 4) throw new IllegalArgumentException("bad_pubkey");
    BigInteger x = new BigInteger(1, java.util.Arrays.copyOfRange(r, 1, 33));
    BigInteger y = new BigInteger(1, java.util.Arrays.copyOfRange(r, 33, 65));
    ECParameterSpec spec = ecSpec();
    // Explicit on-curve check: y^2 == x^3 + a*x + b (mod p), 0 <= x,y < p.
    EllipticCurve curve = spec.getCurve();
    BigInteger p = ((ECFieldFp) curve.getField()).getP();
    if (x.signum() < 0 || y.signum() < 0 || x.compareTo(p) >= 0 || y.compareTo(p) >= 0)
      throw new IllegalArgumentException("bad_pubkey");
    BigInteger lhs = y.modPow(BigInteger.valueOf(2), p);
    BigInteger rhs = x.modPow(BigInteger.valueOf(3), p)
        .add(curve.getA().multiply(x)).add(curve.getB()).mod(p);
    if (!lhs.equals(rhs)) throw new IllegalArgumentException("bad_pubkey");
    return KeyFactory.getInstance("EC")
        .generatePublic(new ECPublicKeySpec(new ECPoint(x, y), spec));
  }
  /** 32-byte pairing secret per protocol v1 (see class doc). */
  public static byte[] derive(PrivateKey priv, String peerPubRaw, String pairingId)
      throws Exception {
    KeyAgreement ka = KeyAgreement.getInstance("ECDH");
    ka.init(priv);
    ka.doPhase(pubFromRaw(peerPubRaw), true);
    byte[] raw = ka.generateSecret();
    // Normalize to the 32-byte big-endian X coordinate.
    BigInteger v = new BigInteger(1, raw);
    byte[] xb = v.toByteArray();
    byte[] x = new byte[32];
    System.arraycopy(xb, Math.max(0, xb.length - 32), x,
        Math.max(0, 32 - xb.length), Math.min(32, xb.length));
    return hkdf(x, pairingId.getBytes(StandardCharsets.UTF_8),
        "muse-bridge-v1".getBytes(StandardCharsets.UTF_8), 32);
  }
  public static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int len) {
    byte[] prk = hmac(salt.length == 0 ? new byte[32] : salt, ikm);
    byte[] out = new byte[len];
    byte[] t = new byte[0];
    int done = 0;
    byte ctr = 1;
    while (done < len) {
      byte[] in = new byte[t.length + info.length + 1];
      System.arraycopy(t, 0, in, 0, t.length);
      System.arraycopy(info, 0, in, t.length, info.length);
      in[in.length - 1] = ctr++;
      t = hmac(prk, in);
      int n = Math.min(32, len - done);
      System.arraycopy(t, 0, out, done, n);
      done += n;
    }
    return out;
  }
  /** 6-digit SAS bound to both public keys, the room and the requested scopes. */
  public static String sas(byte[] secret, String pairingId, String phonePub,
      String clientPub, String room, String scopesCsv) {
    String msg = "sas:" + pairingId + ":" + phonePub + ":" + clientPub + ":"
        + room + ":" + scopesCsv;
    byte[] h = hmac(secret, msg.getBytes(StandardCharsets.UTF_8));
    long v = ((h[0] & 0xffL) << 24) | ((h[1] & 0xffL) << 16)
        | ((h[2] & 0xffL) << 8) | (h[3] & 0xffL);
    return String.format("%06d", v % 1000000);
  }

  // ---- Client secrets wrapped with an Android Keystore AES-GCM key ----
  static SecretKey wrapKey() throws Exception {
    KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
    ks.load(null);
    if (ks.containsAlias("musebridge-wrap"))
      return (SecretKey) ks.getKey("musebridge-wrap", null);
    KeyGenerator g = KeyGenerator.getInstance(
        KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
    g.init(new KeyGenParameterSpec.Builder("musebridge-wrap",
        KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
    return g.generateKey();
  }
  /** No plaintext fallback: if the Keystore is unavailable, pairing fails
   *  loudly instead of storing a recoverable secret. */
  public static String wrapSecret(byte[] secret) {
    try {
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.ENCRYPT_MODE, wrapKey());
      return "ks1:" + b64url(c.getIV()) + ":" + b64url(c.doFinal(secret));
    } catch (Exception e) {
      throw new IllegalStateException("keystore_unavailable");
    }
  }
  public static byte[] unwrapSecret(String s) {
    try {
      String[] p = s.split(":");
      if (p.length != 3 || !"ks1".equals(p[0])) return null;
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.DECRYPT_MODE, wrapKey(),
          new GCMParameterSpec(128, unb64url(p[1])));
      return c.doFinal(unb64url(p[2]));
    } catch (Exception e) { return null; }
  }
  public static boolean keystoreOk() {
    try { wrapKey(); return true; } catch (Exception e) { return false; }
  }

  // ---- E2E envelope: AES-256-GCM, nonce prefix, AAD bound to the request ----
  public static byte[] e2eKey(byte[] secret) {
    return hkdf(secret, "muse-bridge-e2e".getBytes(StandardCharsets.UTF_8),
        "aes256gcm".getBytes(StandardCharsets.UTF_8), 32);
  }
  public static String encryptE2e(byte[] secret, String plain, String aad)
      throws Exception {
    byte[] nonce = new byte[12];
    new SecureRandom().nextBytes(nonce);
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(e2eKey(secret), "AES"),
        new GCMParameterSpec(128, nonce));
    c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
    byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
    byte[] out = new byte[12 + ct.length];
    System.arraycopy(nonce, 0, out, 0, 12);
    System.arraycopy(ct, 0, out, 12, ct.length);
    return b64url(out);
  }
  public static String decryptE2e(byte[] secret, String enc, String aad)
      throws Exception {
    byte[] raw = unb64url(enc);
    if (raw.length < 12 + 16) throw new IllegalArgumentException("bad_ciphertext");
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(e2eKey(secret), "AES"),
        new GCMParameterSpec(128, java.util.Arrays.copyOfRange(raw, 0, 12)));
    c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
    return new String(c.doFinal(
        java.util.Arrays.copyOfRange(raw, 12, raw.length)), StandardCharsets.UTF_8);
  }
}
