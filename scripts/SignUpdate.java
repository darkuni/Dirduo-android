import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/**
 * Signs a DirDuo Drive program for one version, so installed copies accept it as an update. Writes <exe>.sig.
 * Usage: DIRDUO_KEYSTORE=... DIRDUO_KEYSTORE_PASSWORD=... java SignUpdate.java <version> <exe> [file for the certificate]
 */
class SignUpdate {
    public static void main(String[] a) throws Exception {
        char[] secret = System.getenv("DIRDUO_KEYSTORE_PASSWORD").strip().toCharArray();
        KeyStore k = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(System.getenv("DIRDUO_KEYSTORE"))) { k.load(in, secret); }
        String alias = null;
        for (String x : Collections.list(k.aliases())) if (k.isKeyEntry(x)) alias = x;
        Path exe = Path.of(a[1]);
        String sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(exe)));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign((PrivateKey) k.getKey(alias, secret));
        s.update(("DirDuo Drive update\n" + a[0] + "\n" + sum + "\n").getBytes(StandardCharsets.US_ASCII));
        Files.write(Path.of(a[1] + ".sig"), s.sign());
        if (a.length > 2) Files.writeString(Path.of(a[2]), Base64.getEncoder().encodeToString(k.getCertificate(alias).getEncoded()));
        System.out.println("Signed " + exe.getFileName() + " as " + a[0]);
    }
}
