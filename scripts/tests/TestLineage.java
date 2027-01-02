import com.android.apksig.*;
import java.io.File;
class TestLineage {
    public static void main(String[] args) throws Exception {
        var c = SignPlayBundle.certificate(args[0]);
        var s =
            new SigningCertificateLineage.SignerConfig.Builder(new KeyConfig.Kms("local-approval", "test"), c)
                .build();
        new SigningCertificateLineage.Builder(s)
            .setOriginalCapabilities(new SigningCertificateLineage.SignerCapabilities.Builder()
                    .setSharedUid(false)
                    .setRollback(false)
                    .setAuth(false)
                    .setInstalledData(true)
                    .setPermission(true)
                    .build())
            .setMinSdkVersion(28)
            .build()
            .writeToFile(new File(args[1]));
    }
}
