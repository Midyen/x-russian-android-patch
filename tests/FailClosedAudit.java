import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipFile;

/** Prove that a discarded compatibility plan left no working entry point in a continued APK. */
public final class FailClosedAudit {
    private static final String RUNTIME = "Lapp/xrussian/translator/";

    public static void main(String[] args) throws Exception {
        File apk = new File(args[0]);
        try (ZipFile zip = new ZipFile(apk); InputStream data = zip.getInputStream(zip.getEntry("AndroidManifest.xml"))) {
            byte[] binary = data.readAllBytes();
            String utf8 = new String(binary, StandardCharsets.UTF_8);
            String utf16Aligned = new String(binary, StandardCharsets.UTF_16LE);
            String utf16Unaligned = new String(binary, 1, binary.length - 1, StandardCharsets.UTF_16LE);
            for (String component : new String[]{"LauncherActivity", "AuthKeepAlive"}) {
                String name = "app.xrussian.translator." + component;
                if (utf8.contains(name) || utf16Aligned.contains(name) || utf16Unaligned.contains(name))
                    throw new AssertionError("Rejected translation component in manifest: " + name);
            }
        }

        var binary = DexFileFactory.loadDexContainer(apk, Opcodes.getDefault());
        int visited = 0;
        for (String entry : binary.getDexEntryNames()) {
            for (ClassDef owner : binary.getEntry(entry).getDexFile().getClasses()) {
                if (owner.getType().startsWith(RUNTIME)) continue;
                visited++;
                if (owner.getInterfaces().stream().anyMatch(type -> type.startsWith(RUNTIME)))
                    throw new AssertionError("Rejected translation interface attached to " + owner.getType());
                for (Method method : owner.getMethods()) {
                    if (method.getName().startsWith("xrussianTranslation"))
                        throw new AssertionError("Rejected translation bridge installed: " + method);
                    if (method.getImplementation() == null) continue;
                    for (var instruction : method.getImplementation().getInstructions()) {
                        if (instruction instanceof ReferenceInstruction reference && reference.getReference().toString().contains(RUNTIME))
                            throw new AssertionError("Rejected translation method referenced from " + method);
                    }
                }
            }
        }
        if (visited < 10_000) throw new AssertionError("Expected the complete X application DEX");
        System.out.printf("PASS: late incompatibility permits continued APK without translator components or references in %,d app classes%n", visited);
    }
}
