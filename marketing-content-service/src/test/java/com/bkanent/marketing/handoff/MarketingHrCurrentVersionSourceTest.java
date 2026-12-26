package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MarketingHrCurrentVersionSourceTest {
    @Test void sourceReadUsesTheExactFrozenVersionNotTheRegistrationSketch() throws Exception {
        var jdbc=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        var fixtures=Path.of("../scripts/verification/fixtures");
        if(!Files.isDirectory(fixtures))fixtures=Path.of("scripts/verification/fixtures");
        var sql=Files.readString(fixtures.resolve("marketing-hr-handoff-ingress.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","");
        for(var statement:sql.split(";\\s*\\n"))if(!statement.isBlank())jdbc.execute(statement);
        var initial=MarketingHrNativeLibraryFixture.caseFixture(jdbc,101,102);
        var current=new Target(initial.source(),initial.originalStore(),2,digest("真实新版完整清单"));
        var keys=KeyPairGenerator.getInstance("Ed25519");
        var market=keys.generateKeyPair();var agent=keys.generateKeyPair();var listing=keys.generateKeyPair();
        var marketPin=new Pin("test-marketing",market.getPublic());
        var agentPin=new Pin("test-agent",agent.getPublic());
        var listingPin=new Pin("test-listing",listing.getPublic());
        var clock=Clock.fixed(Instant.now(),ZoneOffset.UTC);
        var agentRpc=mock(HrHandoffAgentExecutionRpc.class);
        var listingRpc=mock(HrHandoffListingVacantRpc.class);
        var seenAgent=new ArrayList<Target>();var seenListing=new ArrayList<Target>();
        when(agentRpc.source(any())).thenAnswer(a->{
            var request=a.<HrHandoffAgentExecutionRpc.ScopeRequest>getArgument(0);
            request.verify(HrHandoffAgentExecutionRpc.Read.SOURCE,marketPin,clock.instant());
            seenAgent.add(request.target());
            return seal(Domain.AGENT,request.target(),request.nonce(),agentPin,agent.getPrivate(),clock);
        });
        when(listingRpc.source(any())).thenAnswer(a->{
            var request=a.<HrHandoffListingVacantRpc.ScopeRequest>getArgument(0);
            request.verify(HrHandoffListingVacantRpc.Read.SOURCE,marketPin,clock.instant());
            seenListing.add(request.target());
            return seal(Domain.LISTING,request.target(),request.nonce(),listingPin,listing.getPrivate(),clock);
        });
        var a=new MarketingHrAgentExecutionConfiguration.AgentWriter(agentRpc,marketPin,agentPin,market.getPrivate(),clock);
        var l=new MarketingHrListingExecutionConfiguration.ListingWriter(listingRpc,marketPin,listingPin,market.getPrivate(),clock);
        a.readVacant(jdbc,11,initial.source(),111,UUID.randomUUID());
        l.readVacant(jdbc,11,initial.source(),111,UUID.randomUUID());
        a.readTarget(jdbc,11,current,UUID.randomUUID());
        l.readTarget(jdbc,11,current,UUID.randomUUID());
        assertEquals(List.of(new Target(initial.source(),111,1,digest("agent-native-vacant-source-only")),current),seenAgent);
        assertEquals(List.of(new Target(initial.source(),111,1,digest("listing-native-vacant-source-only")),current),seenListing);
        var wrong=new Target(new HrHandoffCustomerOriginRpc.CaseSource(initial.source().caseRef(),11,101,103,initial.source().registeredDigest()),111,2,current.manifestDigest());
        assertThrows(AuthzException.class,()->a.readTarget(jdbc,11,wrong,UUID.randomUUID()));
        assertThrows(AuthzException.class,()->l.readTarget(jdbc,11,wrong,UUID.randomUUID()));
        verify(agentRpc,times(2)).source(any());verify(listingRpc,times(2)).source(any());
        verifyNoMoreInteractions(agentRpc,listingRpc);
    }
    private static SourceSeal seal(Domain d,Target t,UUID n,Pin signer,PrivateKey key,Clock clock){
        long at=clock.instant().getEpochSecond();
        var families=Arrays.stream(Family.values()).filter(f->f.domain()==d)
                .map(f->new FamilyCut(f,digest("fixture-coverage:"+f),List.of())).toList();
        var u=new SourceSeal(d,caseKey(t.source(),t.originalStore()),n,families,at,at+8,signer.id(),null);
        return new SourceSeal(d,u.caseKey(),n,families,at,at+8,signer.id(),ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign("bkanent:hr-handoff:completion:v1:source:"+d.name().toLowerCase(Locale.ROOT),AuthzContract.ALGORITHM,u.bytes(),key)));
    }
}
