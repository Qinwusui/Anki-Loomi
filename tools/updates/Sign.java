import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.HexFormat;
import java.util.Properties;
import java.util.zip.ZipFile;
import jdk.security.jarsigner.JarSigner;

/** 凭据仅由当前 JVM 从本地文件读取，口令不会进入构建参数或命令行。 */
public final class Sign {
    /** 读取 AGP 的本地签名配置，调试渠道只允许使用标准 Android 测试证书。 */
    private static KeyStore.PrivateKeyEntry signingKey(String channel) throws Exception {
        Path store;
        String alias;
        char[] storePassword;
        char[] keyPassword;
        if (channel.equals("debug")) {
            store = Path.of(System.getProperty("user.home"), ".android", "debug.keystore");
            alias = "AndroidDebugKey";
            storePassword = keyPassword = "android".toCharArray();
        } else {
            Path config = Path.of(System.getenv("LOOMI_KEYSTORE_PROPERTIES")).toAbsolutePath();
            Properties props = new Properties();
            try (InputStream stream = Files.newInputStream(config)) {
                props.load(stream);
            }
            store = config.resolveSibling(props.getProperty("storeFile"));
            alias = props.getProperty("keyAlias");
            storePassword = props.getProperty("storePassword").toCharArray();
            keyPassword = props.getProperty("keyPassword").toCharArray();
        }
        KeyStore keys = KeyStore.getInstance(store.toFile(), storePassword);
        return (KeyStore.PrivateKeyEntry) keys.getEntry(alias, new KeyStore.PasswordProtection(keyPassword));
    }

    /** 签名 Tinker 的 JAR 元数据或原始 protobuf 字节，并确认密钥属于基准 APK。 */
    public static void main(String[] args) throws Exception {
        var key = signingKey(args[0]);
        byte[] der = key.getCertificate().getEncoded();
        String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(der));
        if (!fingerprint.equals(args[1])) throw new SecurityException("APK certificate mismatch");
        Path dir = Path.of(args[2]);
        if (args.length == 4) {
            try (ZipFile patch = new ZipFile(args[3]);
                 OutputStream dest = Files.newOutputStream(dir.resolve("patch.apk"))) {
                new JarSigner.Builder(key).digestAlgorithm("SHA-256").build().sign(patch, dest);
            }
            return;
        }
        String algorithm = switch (key.getPrivateKey().getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            default -> throw new SecurityException("Unsupported signing algorithm");
        };
        Files.write(dir.resolve("cert.der"), der);
        for (String name : new String[]{"config", "withdrawal"}) {
            Signature signer = Signature.getInstance(algorithm);
            signer.initSign(key.getPrivateKey());
            signer.update(Files.readAllBytes(dir.resolve(name + ".raw")));
            Files.write(dir.resolve(name + ".sig"), signer.sign());
        }
    }
}
