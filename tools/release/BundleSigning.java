import app.morphe.patcher.patch.PatchBundleSignature;
import java.io.File;

/** Use Morphe's own embedded-signature format so Manager can pin the release signer. */
class BundleSigning {
    public static void main(String[] args) {
        if (args.length != 1) throw new IllegalArgumentException("Expected the .mpp file");
        String key = System.getenv("MORPHE_SIGNING_KEY");
        if (key == null || key.isBlank()) return;
        File bundle = new File(args[0]);
        var format = PatchBundleSignature.INSTANCE;
        try {
            String publicKey = format.sign(bundle, key);
            if (!publicKey.equals(format.verify(bundle))) {
                throw new IllegalStateException("The bundle signature failed verification");
            }
            System.out.println(publicKey);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid signing key or patch bundle");
        }
    }
}
