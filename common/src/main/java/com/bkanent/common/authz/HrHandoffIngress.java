package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/** 仅允许 HR 发起业务交接；签名不能代表任何用户、读取或接收决定。 */
public final class HrHandoffIngress {
    public static final String PROFILE="handoff-hr-rehearsal";
    public static final String SWITCH="handoff.hr-rehearsal.enabled";
    public static final String KEY_ID="handoff.hr-rehearsal.key-id";
    public static final String PUBLIC_KEY="handoff.hr-rehearsal.public-key";
    public static final String CALLER="hr-system";
    public static final String PATH="/marketing/handoff/hr-requests";
    public static final int MAX_BYTES=4096;
    private static final String TAG="HR_HANDOFF_INGRESS_V1";
    private static final String PURPOSE="bkanent:hr-to-marketing:handoff-ingress:v1";
    private static final java.util.regex.Pattern KEY=java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,95}");
    private static final Base64.Encoder ENCODE=Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODE=Base64.getUrlDecoder();
    private HrHandoffIngress() { }

    public enum Kind { TRANSFER, RESIGNATION }

    public record Request(UUID requestId,Kind kind,long outgoing,long receiver,String reason) {
        public Request {
            if (requestId==null || (requestId.getMostSignificantBits()==0 && requestId.getLeastSignificantBits()==0)
                    || kind==null || outgoing<1 || receiver<1 || outgoing==receiver || reason==null || reason.isBlank()
                    || reason.length()>512 || reason.codePoints().anyMatch(Character::isISOControl)
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(reason)) throw invalid();
        }
        private String canonical() {
            return String.join("\n",requestId.toString(),kind.name(),Long.toString(outgoing),Long.toString(receiver),
                    ENCODE.encodeToString(reason.getBytes(StandardCharsets.UTF_8)));
        }
        public String digest() { return hash("HR_HANDOFF_BUSINESS_V1\n"+canonical()); }
        @Override public String toString() { return "HrHandoffRequest[受限]"; }
    }
    public record Wire(byte[] wire) {
        public Wire { wire=wire.clone(); }
        @Override public byte[] wire() { return wire.clone(); }
        @Override public String toString() { return "HrHandoffWire[受限]"; }
    }
    public record Permit(Request request,String nonceDigest,long expiresAt) {
        @Override public String toString() { return "HrHandoffPermit[仅发起]"; }
    }

    public static Wire sign(Request request,String keyId,String nonce,long issued,long expires,PrivateKey key) {
        if (request==null || key==null) throw invalid();
        demandMeta(keyId,nonce,issued,expires);
        String frame=frame(request,keyId,nonce,issued,expires);
        byte[] proof=ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,frame.getBytes(StandardCharsets.US_ASCII),key);
        return new Wire((frame+ServiceIdentityCrypto.encodeSignature(proof)+"\n").getBytes(StandardCharsets.US_ASCII));
    }

    public static Permit verify(byte[] wire,String method,String rawPath,String rawQuery,String expectedKeyId,PublicKey key,Instant now) {
        if (!"POST".equals(method) || !PATH.equals(rawPath) || rawQuery!=null || key==null || now==null)
            throw denied();
        if (wire==null || wire.length<1 || wire.length>MAX_BYTES) throw denied();
        for(byte b:wire) if (b!='\n' && (b<32 || b>126)) throw denied();
        String text=new String(wire,StandardCharsets.US_ASCII);
        String[] x=text.split("\n",-1);
        if (x.length!=15 || !TAG.equals(x[0]) || !CALLER.equals(x[1]) || !method.equals(x[2]) || !PATH.equals(x[3])
                || !x[4].equals(expectedKeyId) || !x[14].isEmpty()) throw denied();
        try {
            long issued=Long.parseLong(x[6]),expires=Long.parseLong(x[7]);
            demandMeta(x[4],x[5],issued,expires);
            long second=now.getEpochSecond();
            if (issued>second || second>=expires) throw denied();
            byte[] rationale=DECODE.decode(x[12]);
            String reason=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(rationale)).toString();
            var request=new Request(UUID.fromString(x[8]),Kind.valueOf(x[9]),Long.parseLong(x[10]),Long.parseLong(x[11]),reason);
            String canonical=frame(request,x[4],x[5],issued,expires);
            if (!text.equals(canonical+x[13]+"\n") || !ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,
                    canonical.getBytes(StandardCharsets.US_ASCII),ServiceIdentityCrypto.decodeSignature(x[13]),key)) throw denied();
            return new Permit(request,hash(x[5]),expires);
        } catch (IllegalArgumentException | CharacterCodingException | AuthzException malformed) { throw denied(); }
    }

    private static void demandMeta(String id,String nonce,long issued,long expires) {
        if (id==null || !KEY.matcher(id).matches() || nonce==null || !nonce.matches("[A-Za-z0-9_-]{43}")
                || !nonce.equals(ENCODE.encodeToString(DECODE.decode(nonce))) || issued<=0 || expires<=issued || expires-issued>60) throw invalid();
    }
    private static String frame(Request r,String id,String nonce,long issued,long expires) {
        return String.join("\n",TAG,CALLER,"POST",PATH,id,nonce,Long.toString(issued),Long.toString(expires),r.canonical())+"\n";
    }
    private static String hash(String s) { return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.US_ASCII)); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
