package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static com.bkanent.common.authz.HrHandoffDomainSnapshotTaskRpc.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;
import java.util.function.Function;

/** 每域显式绑定自己的实际只读原源；用户/中央不能向此入口提交任意任务代码。 */
public final class HrHandoffDomainSnapshotTaskProvider {
    private HrHandoffDomainSnapshotTaskProvider(){}
    public static HrHandoffDomainSnapshotTaskRpc create(Domain domain,HrHandoffDomainSnapshotTaskRunner runner,HrHandoffInventoryEvidenceRpc actualAuth,
            Pin market,Pin source,Pin auth,PrivateKey signer,Clock clock,Function<HrHandoffDomainSourceObservation,HrHandoffDomainSnapshotTaskRunner.Captured> actualSource){
        Objects.requireNonNull(domain);Objects.requireNonNull(runner);Objects.requireNonNull(actualAuth);Objects.requireNonNull(actualSource);
        if(market.key().equals(source.key())||auth.key().equals(source.key())||auth.key().equals(market.key()))throw denied();
        return new HrHandoffDomainSnapshotTaskRpc(){
            @Override public View start(Start input){
                if(input==null)throw denied();
                input.verify(domain,market,auth,clock.instant());
                var observation=new HrHandoffDomainSourceObservation(actualAuth,input.original(),input.actual(),domain,market,source,auth,signer,clock);
                var actual=runner.start(input.key(),observation,actualSource);
                var now=clock.instant();input.verify(domain,market,auth,now);
                return View.sign(input,actual.state(),actual.root(),actual.pages(),actual.failure(),now,source.id(),signer);
            }
            @Override public View status(Query input){
                if(input==null)throw denied();input.verify(domain,market,clock.instant());
                // 仅查原实际技术任务，不再开盘点，不给已失效命令任何新权限。
                var actual=runner.readKnown(input.key());
                if(actual==null){
                    var k=input.key();
                    // 仅对实际仍受权的原域capture证明本库未受理。不以查无/过时/无权为新开始依据。
                    var q=HrHandoffInventoryEvidenceRpc.DomainQuery.sign(k.target(),k.userRequest(),k.command(),k.mode(),k.attempt(),domain,k.capture(),
                            clock.instant(),source.id(),signer);
                    var present=actualAuth.observe(q);
                    if(present==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                    present.verify(q,auth,clock.instant());
                    // 原用户请求可以并发刚被受理；答前再核本库，不把早先空结果当当前事实。
                    actual=runner.readKnown(k);
                }
                var now=clock.instant();input.verify(domain,market,now);
                if(actual==null)return View.sign(input,State.NOT_ACCEPTED,null,0,null,now,source.id(),signer);
                return View.sign(input,actual.state(),actual.root(),actual.pages(),actual.failure(),now,source.id(),signer);
            }
        };
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
