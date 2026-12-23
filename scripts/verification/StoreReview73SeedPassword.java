import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

// 借用实际 Auth 依赖的密码编码器，仅生成隔离口令参数，不输出明文。
class StoreReview73SeedPassword {
    public static void main(String[] args) throws Exception {
        if (!"1".equals(System.getenv("BK_REVIEW73_ISOLATED_NATIVE")) || args.length != 1)
            throw new IllegalArgumentException("必须显式指定隔离演习");
        Path file = Path.of(args[0]);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.getPosixFilePermissions(file).stream().anyMatch(p -> p.name().startsWith("GROUP") || p.name().startsWith("OTHERS")))
            throw new IllegalArgumentException("测试密码文件必须仅本人可读");
        String secret = Files.readString(file).strip();
        if (secret.length() < 20 || secret.length() > 64) throw new IllegalArgumentException("隔离口令长度不合规");
        String hash = new BCryptPasswordEncoder().encode(secret);
        System.out.println("SET @review73_bcrypt = '" + hash + "';");
    }
}
