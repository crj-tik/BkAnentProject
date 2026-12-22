import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import com.bkanent.common.model.MediaImageEvidence;
import com.bkanent.common.model.MediaImageFact;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 为一次性回环样本签发与现有 Media 相同的图事实，不写业务库。 */
public final class PackagedV2ApplicationMedia {
    public static void main(String[] args)throws Exception {
        if(args.length!=7||NetworkInterface.networkInterfaces().anyMatch(n->!"lo".equals(n.getName())))
            throw new IllegalArgumentException("仅当次隔离回环");
        var dir=Path.of(args[0]).toRealPath();
        if(!Files.isRegularFile(dir.resolve("application-v2-target"))
                ||!("103".equals(args[2])||"105".equals(args[2])))throw new IllegalArgumentException("非法独立样本");
        var fact=new MediaImageFact(args[4],args[5],1,args[6]);
        var evidence=new MediaImageEvidence(args[1],args[2],Long.parseLong(args[3]),Instant.now().toEpochMilli(),
                fact,"application-v2-media",null).sign(ServiceIdentityCrypto.loadPrivateKey(dir.resolve("application-v2-media.pem")));
        System.out.print(new ObjectMapper().writeValueAsString(evidence));
    }
}
