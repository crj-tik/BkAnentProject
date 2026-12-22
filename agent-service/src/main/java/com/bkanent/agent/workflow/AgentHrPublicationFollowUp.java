package com.bkanent.agent.workflow;

import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ClickState;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 原发布事实不改。只在真提交命令下持久交接跟进责任，不代替部门核实、登录、确认或重发。 */
final class AgentHrPublicationFollowUp {
    private static final String SIGN="bkanent:marketing-to-agent:hr-handoff:follow-up:v1";
    private static final int LIMIT=64;
    record Locator(long department,String run,String request) {
        Locator { if(department<1 || !id(run) || !id(request)) throw denied(); }
    }
    record Item(String pointer,String version,ClickState stage,long planDeadline,Long loginDeadline) {
        Item { if(!hash(pointer) || !hash(version) || stage==null || planDeadline<=0
                || (stage==ClickState.WAIT_LOGIN_NO_ATTEMPT ? loginDeadline==null || loginDeadline<=0 || loginDeadline>planDeadline : loginDeadline!=null)) throw denied(); }
    }
    record Order(Target target,Locator original,Item item,String manifest,String approved,Map<Domain,String> prepared,
            UserSeal accept,UserSeal review,UserSeal activation,UUID nonce,long issued,long expires,String keyId,String signature) {
        Order {
            if(target==null || original==null || item==null || manifest==null || manifest.length()>80000 || !hash(approved)
                    || accept==null || review==null || activation==null || nonce==null || prepared==null || prepared.size()!=Domain.values().length
                    || keyId==null || !keyId.matches("[A-Za-z0-9._-]{1,96}")) throw denied();
            prepared=Map.copyOf(prepared); for(var d:Domain.values()) if(!hash(prepared.get(d))) throw denied();
        }
        byte[] bytes() { return ascii(agreement()+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId); }
        String agreement() { return digest(String.join("\n",target.binding(),Long.toString(original.department()),original.run(),original.request(),
                item.pointer(),item.version(),item.stage().name(),Long.toString(item.planDeadline()),Objects.toString(item.loginDeadline(),"-"),
                digest(manifest),approved,preparedHash(),digest(new String(accept.bytes(),StandardCharsets.US_ASCII)+"\n"+accept.signature()),
                digest(new String(review.bytes(),StandardCharsets.US_ASCII)+"\n"+review.signature()),
                digest(new String(activation.bytes(),StandardCharsets.US_ASCII)+"\n"+activation.signature()))); }
        String preparedHash() { return digest(approved+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(prepared::get).toList())); }
        void verify(Pin marketing,Pin auth,Instant now) {
            try {
                long t=now.getEpochSecond();
                if (issued<=0 || issued>t || expires<=t || expires-issued>8 || !marketing.id().equals(keyId) || signature==null
                        || !target.manifestDigest().equals(digest(manifest)) || !archived(this)
                        || !ServiceIdentityCrypto.verify(SIGN,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),marketing.key())
                        || accept.issued()>review.issued() || review.issued()>activation.issued() || activation.issued()>issued || review.actor()!=activation.actor()
                        || review.actor()==target.source().outgoing() || review.actor()==target.source().receiver()
                        || accept.actor()!=target.source().receiver() || accept.recipientBroker()!=review.recipientBroker()
                        || review.recipientBroker()<1 || review.recipientBroker()!=activation.recipientBroker()
                        || !activation.request().equals(UUID.nameUUIDFromBytes(ascii("activate:"+target.binding()+":"+review.request())))
                        || !review.previousStep().equals(digest(Action.RECIPIENT_ACCEPT.name()+"\n"+target.binding()+"\n"+accept.actor()+"\n"+accept.request()+"\n"+target.manifestDigest()))
                        || !approved.equals(digest(Action.INDEPENDENT_REVIEW.name()+"\n"+target.binding()+"\n"+review.actor()+"\n"+review.request()+"\n"+review.previousStep()))) throw denied();
                accept.verify(Action.RECIPIENT_ACCEPT,target,accept.request(),target.source().receiver(),accept.originalRequestDigest(),target.manifestDigest(),auth,Instant.ofEpochSecond(accept.issued()));
                review.verify(Action.INDEPENDENT_REVIEW,target,review.request(),review.actor(),review.originalRequestDigest(),review.previousStep(),auth,Instant.ofEpochSecond(review.issued()));
                activation.verify(Action.ACTIVATE,target,activation.request(),review.actor(),activation.originalRequestDigest(),preparedHash(),auth,Instant.ofEpochSecond(activation.issued()));
            } catch(IllegalArgumentException invalid) { throw denied(); }
        }
        // 不记录原始请求/签名文字；回执仅指本站内跟进记录， 禁止作为 Agent 全域正式生效凭据。
        @Override public String toString() { return "AgentHrFollowUpOrder[受限]"; }
    }
    private final JdbcTemplate jdbc;
    private final SupervisedPublicationStore source;
    private final Pin marketing,auth;
    private final long company;
    private final Clock clock;
    private final TransactionTemplate tx;
    AgentHrPublicationFollowUp(JdbcTemplate jdbc,ObjectMapper json,long company,Pin marketing,Pin auth,Clock clock) {
        if(company<1 || marketing==null || auth==null || marketing.key().equals(auth.key()) || clock==null) throw denied();
        this.jdbc=Objects.requireNonNull(jdbc);this.company=company;this.marketing=marketing;this.auth=auth;this.clock=clock;
        var tm=new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        source=new SupervisedPublicationStore(jdbc,json,tm);
        tx=new TransactionTemplate(tm);tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
    }
    Item observe(Target target,Locator original) {
        root(target,original);
        try { return tx.execute(w->capture(target,original)); }
        catch (DataAccessException | TransactionException readFailed) { throw unavailable(); }
    }
    String applyCommitted(Order order) {
        if(order==null) throw denied();root(order.target(),order.original()); order.verify(marketing,auth,clock.instant());
        try { return Objects.requireNonNull(tx.execute(status->{
            var t=order.target();var where=order.original();
            // 先锁同一本地工作，再锁跟进指针；原工作及投递账均不改，也不触发执行。
            var actor=Long.toString(t.source().outgoing());
            if(source.find(where.run(),actor,where.department(),true)==null) throw conflict();
            var prior=jdbc.queryForList("SELECT agreement_digest FROM agent_hr_publication_follow_up WHERE original_run=? AND original_request=? FOR UPDATE",
                    String.class,where.run(),where.request());
            String receipt=order.agreement();
            if(!prior.isEmpty()) {
                if(!prior.equals(List.of(receipt))) throw conflict();
                order.verify(marketing,auth,clock.instant());return receipt;
            }
            var current=capture(t,where);if(!order.item().equals(current)) throw conflict();
            if(jdbc.update("""
                 INSERT INTO agent_hr_publication_follow_up(original_run,original_request,case_ref,case_version,target_digest,item_ref,item_version,
                   agreement_digest,receiver_user,receiver_broker,original_store,original_department,follow_up_kind,plan_deadline_ms,old_login_deadline_ms)
                 VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                 """,where.run(),where.request(),t.source().caseRef().toString(),t.version(),t.binding(),current.pointer(),current.version(),
                    receipt,t.source().receiver(),order.activation().recipientBroker(),t.originalStore(),where.department(),current.stage().name(),
                    current.planDeadline(),current.loginDeadline())!=1) throw conflict();
            order.verify(marketing,auth,clock.instant());return receipt;
        })); } catch (DataAccessException | TransactionException writeFailed) { throw unavailable(); }
    }
    private Item capture(Target t,Locator where) {
        var actor=Long.toString(t.source().outgoing());
        var row=source.find(where.run(),actor,where.department(),true);var command=source.command(where.run(),where.request());
        if(row==null || row.activeRequest()!=null || row.leaseUntil()!=0 || command==null || command.outbound()==null
                || command.response()==null || !command.response().equals(row.state().outcome()) || row.state().planExpiresMs()==null) throw unavailable();
        // 与 Marketing 双边观察用同一实际事实；正式办理仍在原工作行锁内重核。
        // 远端 alias、成功标志或本案其他项不构成本项证明。
        var facts=source.readHrOriginalClicks(actor,company,clock.millis(),LIMIT);
        if(facts==null)throw unavailable();
        var matched=facts.stream().filter(f->f.originalPrepare().department()==where.department()
                && f.originalPrepare().task().equals(row.state().rootMessage())
                && f.originalPrepare().deadlineMillis()==row.state().planExpiresMs()
                && f.click().equals(command.outbound().path("messageId").asText())
                && f.parentWait().equals(command.outbound().path("inReplyTo").asText())
                && f.result().equals(command.response().path("messageId").asText())).toList();
        if(matched.size()!=1)throw unavailable();
        var fact=matched.get(0);
        var subject=new HrHandoffAgentPrepareRpc.Subject(t.source());
        var stage=fact.stage()==HrHandoffAgentPrepareRpc.ClickStage.ORIGINAL_WAIT_LOGIN?ClickState.WAIT_LOGIN_NO_ATTEMPT:ClickState.OUTCOME_UNKNOWN;
        return new Item(fact.stationPointer(subject),fact.join(subject),stage,fact.originalPrepare().deadlineMillis(),
                stage==ClickState.WAIT_LOGIN_NO_ATTEMPT?fact.deadline():null);
    }
    private static boolean archived(Order o) {
        var lines=o.manifest().split("\n",-1); int i=0,found=0;
        if(lines.length<5 || !lines[i++].equals("HR_CASE_SET_V1:"+HrHandoffCompletionEvidence.caseKey(o.target().source(),o.target().originalStore()))) return false;
        var expected=o.item().stage()==ClickState.WAIT_LOGIN_NO_ATTEMPT?Family.AGENT_WAIT_LOGIN:Family.AGENT_UNKNOWN_RESULT;
        var seen=new HashSet<String>();
        for(var d:Domain.values()) {
            if(i>=lines.length || !lines[i++].matches(d.name()+":[0-9a-f]{64}")) return false;
            for(var f:Family.values()) if(f.domain()==d) {
                if(i>=lines.length || !lines[i].matches(f.name()+":[0-9a-f]{64}:(0|[1-9][0-9]?)")) return false;
                String header=lines[i++]; int n=Integer.parseInt(header.substring(header.lastIndexOf(':')+1)); if(n>LIMIT) return false;
                String prev="";
                while(n-->0) {
                    if(i>=lines.length || !lines[i].matches("[0-9a-f]{64}:[0-9a-f]{64}")) return false;
                    var row=lines[i++];var p=row.substring(0,64);
                    if(prev.compareTo(p)>=0 || !seen.add(p) || seen.size()>256) return false;
                    prev=p;
                    if(p.equals(o.item().pointer())) {
                        if(f!=expected || !row.substring(65).equals(o.item().version())) return false;
                        found++;
                    }
                }
            }
        }
        return i==lines.length && found==1;
    }
    private void root(Target t,Locator l) {
        if(t==null || l==null || t.source().company()!=company || TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
    }
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static boolean id(String s){return s!=null&&s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static boolean hash(String s){return s!=null&&s.matches("[0-9a-f]{64}");}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
