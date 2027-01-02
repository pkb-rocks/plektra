import com.android.apksig.*;
import com.android.apksig.kms.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.*;
import java.security.spec.AlgorithmParameterSpec;
import java.util.*;
import java.util.zip.ZipFile;
import jdk.security.jarsigner.JarSigner;

/** One constrained apksig or JarSigner request. The desktop verifies the final package separately. */
public class MobileBridge implements KmsSignerEngineProvider {
    static boolean asked;
    static String expected;
    static byte[] exchange(byte[] data, String alg) throws SignatureException {
        if (asked || !alg.equals(expected) || data.length > 4096)
            throw new SignatureException("unexpected request");
        asked = true;
        System.out.println(Base64.getEncoder().encodeToString(data));
        System.out.flush();
        try {
            var line = new BufferedReader(new InputStreamReader(System.in)).readLine();
            if (line == null || line.length() > 1024)
                throw new SignatureException("no reply");
            return Base64.getDecoder().decode(line);
        } catch (IOException e) {
            throw new SignatureException(e);
        }
    }
    public String getKmsType() {
        return "local-approval";
    }
    public SignerEngine getInstance(KeyConfig.Kms config, String alg, AlgorithmParameterSpec spec) {
        if (spec != null)
            throw new IllegalArgumentException("unexpected parameters");
        return bytes -> exchange(bytes, alg);
    }
    public static class Reply extends SignatureSpi {
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        protected void engineUpdate(byte b) {
            data.write(b);
        }
        protected void engineUpdate(byte[] b, int off, int len) {
            data.write(b, off, len);
        }
        protected byte[] engineSign() throws SignatureException {
            return exchange(data.toByteArray(), "SHA256withRSA");
        }
        protected void engineInitVerify(PublicKey k) {
            throw new UnsupportedOperationException();
        }
        protected void engineInitSign(PrivateKey k) {
            data.reset();
        }
        protected boolean engineVerify(byte[] b) {
            throw new UnsupportedOperationException();
        }
        @Deprecated
        protected void engineSetParameter(String s, Object o) {
            throw new UnsupportedOperationException();
        }
        @Deprecated
        protected Object engineGetParameter(String s) {
            throw new UnsupportedOperationException();
        }
    }
    public static void main(String[] args) throws Exception {
        File input = new File(args[0]), output = new File(args[1]);
        if (output.exists())
            throw new IOException("destination exists");
        if (input.getName().endsWith(".apk")) {
            expected = "SHA256withECDSA";
            var lineage = SigningCertificateLineage.readFromFile(new File(args[2]));
            var cert = lineage.getCertificatesInLineage().get(0);
            cert.checkValidity();
            var config = new ApkSigner.SignerConfig
                             .Builder("A", new KeyConfig.Kms("local-approval", "A"), List.of(cert))
                             .build();
            new ApkSigner.Builder(List.of(config))
                .setInputApk(input)
                .setOutputApk(output)
                .setSigningCertificateLineage(lineage)
                .setMinSdkVersionForRotation(28)
                .setAlignmentPreserved(true)
                .setV1SigningEnabled(false)
                .setV2SigningEnabled(false)
                .setV3SigningEnabled(true)
                .setV4SigningEnabled(false)
                .build()
                .sign();
        } else {
            expected = "SHA256withRSA";
            var cert = SignPlayBundle.certificate(args[2]);
            cert.checkValidity();
            var chain = CertificateFactory.getInstance("X.509").generateCertPath(List.of(cert));
            var provider = new Provider("ExternalPiv", "1.0", "Plektra local approval") {};
            provider.put("Signature.SHA256withRSA", Reply.class.getName());
            var builder = new JarSigner.Builder(new SignPlayBundle.PivKey(), chain)
                              .digestAlgorithm("SHA-256")
                              .signatureAlgorithm("SHA256withRSA", provider)
                              .signerName("PLEKTRA")
                              .build();
            try (var zip = new ZipFile(input);
                var out = Files.newOutputStream(output.toPath(), StandardOpenOption.CREATE_NEW)) {
                builder.sign(zip, out);
            }
        }
        if (!asked)
            throw new SignatureException("missing request");
    }
}
