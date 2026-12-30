import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.util.zip.ZipFile;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Run on the final JRE. A builder with openat support does not guarantee the runtime has it. */
public class VerifyRuntime {
    public static void main(String[] args) throws Exception {
        try (var root = Files.newDirectoryStream(Path.of("/"))) {
            if (!(root instanceof SecureDirectoryStream<?>))
                throw new IllegalStateException("SecureDirectoryStream required for deletion and cleanup");
            System.out.println(root.getClass().getName());
        }
        try (var jar = new ZipFile("ani-rss.jar")) {
            var entry = jar.getEntry("BOOT-INF/classes/build_info");
            String wanted = "version=" + args[0] + "\nrevision=" + args[1] + "\ncreated=" + args[2] + "\n";
            if (!wanted.equals(new String(jar.getInputStream(entry).readAllBytes(), UTF_8)))
                throw new IllegalStateException("build_info mismatch");
        }
    }
}
