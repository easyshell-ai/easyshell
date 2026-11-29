import com.easyshell.server.util.CryptoUtils;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import java.nio.file.*;

/** Run only on private generated files, with released CryptoUtils and released dependency jars. */
public class ReleasedCredentialFixture {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        CryptoUtils crypto = new CryptoUtils();
        var field = CryptoUtils.class.getDeclaredField("encryptionKey");
        field.setAccessible(true);
        field.set(crypto, Files.readString(root.resolve("fixture-key")));
        crypto.init();
        Files.writeString(root.resolve("fixture-bcrypt"), new BCryptPasswordEncoder().encode(
                Files.readString(root.resolve("fixture-password"))));
        Files.writeString(root.resolve("fixture-ciphertext"), crypto.encrypt(
                Files.readString(root.resolve("fixture-api-key"))));
    }
}
