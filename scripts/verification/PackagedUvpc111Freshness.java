import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.security.PublicKey;
import java.time.*;
import java.util.*;
/** 只读本轮合成已签发布事实，不签发请求、不访问网络，不输出原签名或响应体。 */
public class PackagedUvpc111Freshness {
    static final Set<String> FULL=Set.of("business.review.create.store","business.review.read.store",
            "business.review.plan.write.store","business.review.plan.confirm.store","business.review.observation.read.store");
    public static void main(String[] args) {
        String stage="input";
        try {
            if (!"1".equals(System.getenv("BK_UVPC111_AUTHORIZATION_NATIVE")) || args.length!=5) throw new IllegalStateException();
            String mode=args[0], actor=args[2], profile=args[4];
            if (!Set.of("87007301","87007303","87007302").contains(actor)) throw new IllegalStateException();
            long revision=Long.parseLong(args[3]);
            var keys=Map.of("auth-rehearsal",ServiceIdentityCrypto.decodePublicKey(Files.readString(Path.of(args[1])).strip()));
            var mapper=new ObjectMapper();
            var input=new BufferedReader(new InputStreamReader(System.in,java.nio.charset.StandardCharsets.UTF_8));
            stage="head-wire";
            var head=mapper.readValue(input.readLine(),AuthzFreshness.class);
            stage="snapshot-wire";
            var stored=mapper.readTree(input.readLine());
            var snapshot=mapper.treeToValue(stored.path("snapshot"),AuthorizationSnapshot.class);
            Instant now=Instant.now();
            stage="head-signature-freshness";
            AuthzSignature.verifyFreshness(head,keys,now);
            stage="snapshot-signature";
            AuthzSignature.verifySnapshot(snapshot,keys,now);
            Set<String> expected=new HashSet<>(FULL);
            if ("narrow".equals(profile)) expected.remove("business.review.observation.read.store");
            else if ("empty".equals(profile)) expected.clear();
            else if ("reader".equals(profile)) expected=Set.of("business.review.read.store");
            else if (Set.of("original-report-before","original-report-revoked").contains(profile)) {
                if (!"1".equals(System.getenv("BK_UVPC116_NATIVE")) || !"87007301".equals(actor)) throw new IllegalStateException();
                // 同一原合成发起人还经既有 interview52_prepare 显式授权访谈协助；它不是基线操作。
                expected.add("interview.assist");
                expected.add("interview.asset.submit");
                if ("original-report-before".equals(profile)) expected.add("interview.report.generate");
            }
            else if (!"full".equals(profile)) throw new IllegalStateException();
            stage="identity-version-hash";
            if (!actor.equals(head.userId()) || !actor.equals(snapshot.actorId()) ||
                    head.permissionRevision()!=revision || snapshot.permissionRevision()!=revision ||
                    !head.permissionHash().equals(AuthzCanonicalHash.snapshotHash(snapshot)) ||
                    !head.permissionHash().equals(stored.path("contentHash").asText()) ||
                    head.notAfterEpochSecond()-head.checkedAtEpochSecond()>30 || snapshot.businessAdmin())
                throw new IllegalStateException();
            stage="explicit-role-operations";
            if (!expected.equals(Set.copyOf(snapshot.permissions()))) throw new IllegalStateException();
            System.out.println("UVPC111_REAL_SIGNED_HEAD_SNAPSHOT_VERSION_OK");
            if ("hold".equals(mode)) {
                long end=head.notAfterEpochSecond()+1;
                long wait=Duration.between(Instant.now(),Instant.ofEpochSecond(end)).toMillis();
                if (wait<0 || wait>32000) throw new IllegalStateException();
                Thread.sleep(wait);
                boolean expired=false;
                try {AuthzSignature.verifyFreshness(head,keys,Instant.now());}
                catch(AuthzException denied){expired=denied.code()==AuthzErrorCode.EXPIRED;}
                if(!expired)throw new IllegalStateException();
                System.out.println("UVPC111_REAL_ORIGINAL_SIGNED_FRESHNESS_NATURALLY_EXPIRED");
            } else if(!"live".equals(mode)) throw new IllegalStateException();
        } catch(Exception failure) {
            // 日志只标记类别，不输出签名、数据库内容或凭据。
            if ("1".equals(System.getenv("BK_UVPC116_NATIVE")))
                System.err.println("UVPC116_SIGNED_ATTESTATION_NOT_PROVEN " + stage);
            else System.err.println("UVPC111_READ_ONLY_ATTESTATION_NOT_PROVEN");
            System.exit(1);
        }
    }
}
