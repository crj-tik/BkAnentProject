package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 本域已完成的实际盘点页证明，不是审批、当前操作授权或准备票。 */
public record HrHandoffManifestPage(String target,UUID capture,Family family,String sourceRoot,String coverage,int from,int total,
        List<Item> items,List<HrHandoffStoreDraftJoin.Link> links,long observed,long issued,long expires,String keyId,String signature) implements Serializable {
    public HrHandoffManifestPage{
        AuthzContract.hash(target);AuthzContract.hash(sourceRoot);AuthzContract.hash(coverage);
        AuthzContract.require(capture!=null&&family!=null&&items!=null&&links!=null&&from>=0&&total>=0&&from<=total
                &&from%HrHandoffJdbcPages.PAGE_SIZE==0&&(total==0||from<total)
                &&items.size()==Math.min(HrHandoffJdbcPages.PAGE_SIZE,total-from)&&links.size()<=items.size());
        var immutableItems=List.copyOf(items);
        String previous="";
        for(var item:items){
            AuthzContract.require(item!=null&&previous.compareTo(item.opaqueRef())<0);
            previous=item.opaqueRef();
        }
        AuthzContract.require(HrHandoffStoreDraftJoin.ordered(links).equals(links)
                &&links.stream().map(HrHandoffStoreDraftJoin.Link::item).distinct().count()==links.size()
                &&links.stream().allMatch(l->immutableItems.stream().anyMatch(i->i.opaqueRef().equals(l.item()))));
        items=immutableItems;links=List.copyOf(links);
        AuthzContract.require(observed>0&&observed<=issued);
        AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
    }
    public boolean last(){return from+items.size()==total;}
    public Domain domain(){return family.domain();}
    private String purpose(){return "bkanent:hr-handoff:domain-inventory-page:v1:"+purposeToken(domain());}
    private byte[] bytes(){
        return (target+"\n"+capture+"\n"+family.name()+"\n"+sourceRoot+"\n"+coverage+"\n"+from+"\n"+total+"\n"
                +String.join("\n",items.stream().map(Item::canonical).toList())+"\n"
                +String.join("\n",links.stream().map(HrHandoffStoreDraftJoin.Link::line).toList())+"\n"
                +observed+"\n"+issued+"\n"+expires+"\n"+keyId).getBytes(StandardCharsets.US_ASCII);
    }
    public static HrHandoffManifestPage sign(Target t,UUID capture,Family family,String sourceRoot,String coverage,int from,int total,
            List<Item> items,List<HrHandoffStoreDraftJoin.Link> links,long observed,Instant now,String keyId,PrivateKey key){
        var u=new HrHandoffManifestPage(t.binding(),capture,family,sourceRoot,coverage,from,total,items,links,observed,now.getEpochSecond(),now.getEpochSecond()+8,keyId,null);
        return new HrHandoffManifestPage(u.target,u.capture,u.family,u.sourceRoot,u.coverage,u.from,u.total,u.items,u.links,u.observed,u.issued,u.expires,keyId,
                ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(u.purpose(),AuthzContract.ALGORITHM,u.bytes(),key)));
    }
    public void verify(Target t,Pin pin,Instant now){
        try{AuthzContract.check(t!=null&&target.equals(t.binding())&&pin!=null&&pin.id().equals(keyId)&&signature!=null
                &&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                &&ServiceIdentityCrypto.verify(purpose(),AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),pin.key()),
                AuthzErrorCode.PERMISSION_DENIED);}
        catch(IllegalArgumentException invalid){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
