package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.MarketingHandoffOperations;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.EvidencePair;
import java.time.Instant;

final class MarketingHandoffScope {
    private final MarketingHandoffEvidenceLedger evidence;

    MarketingHandoffScope(MarketingHandoffEvidenceLedger evidence) {
        this.evidence = evidence;
    }

    Scope authorize(long outgoing) {
        return authorize(outgoing, MarketingHandoffStation.ASSIGN);
    }

    Scope authorizeFinalize(long outgoing) {
        return authorize(outgoing, MarketingHandoffOperations.FINALIZE);
    }

    private Scope authorize(long outgoing, String operation) {
        var caller = administrator(operation);
        if (outgoing < 1) throw invalid();
        var pair = evidence.findCanonicalPair(caller.company(), outgoing).orElseThrow(MarketingHandoffScope::denied);
        if (pair.subject().receiver() == caller.actor()) throw denied();
        var scope = new Scope(caller, pair, operation);
        if (MarketingHandoffOperations.FINALIZE.equals(operation)) recheck(scope);
        return scope;
    }

    Instant recheck(Scope scope) {
        if (!scope.admin().equals(administrator(scope.operation()))) throw denied();
        var pair = scope.pair();
        var a = evidence.latest(pair.assignment().key()).orElseThrow(MarketingHandoffScope::conflict);
        var d = evidence.latest(pair.duty().key()).orElseThrow(MarketingHandoffScope::conflict);
        if (a.version() != pair.assignment().version() || d.version() != pair.duty().version()
                || !evidence.matchesCurrentPair(pair.assignment(), pair.duty(), pair.subject())) throw conflict();
        // 办结审核不能由本笔指派人、原经办或接任人兼任。
        if (MarketingHandoffOperations.FINALIZE.equals(scope.operation())
                && (scope.admin().actor() == a.administrator() || scope.admin().actor() == pair.subject().outgoing()
                    || scope.admin().actor() == pair.subject().receiver())) throw denied();
        return a.until().isBefore(d.until()) ? a.until() : d.until();
    }

    long assignmentAdministrator(Scope scope) {
        if (!MarketingHandoffOperations.FINALIZE.equals(scope.operation())) throw denied();
        recheck(scope);
        var version=scope.pair().assignment();
        var actual=evidence.latest(version.key()).orElseThrow(MarketingHandoffScope::conflict);
        if (actual.version()!=version.version()) throw conflict();
        return actual.administrator();
    }

    static long department() {
        var department = AuthzRequestScope.businessIdentity(AuthzContract.DEPARTMENT_IDENTITY);
        if (department == null || department < 1) throw denied();
        return department;
    }

    private static Admin administrator(String operation) {
        AuthzRequestScope.requireOperation(operation);
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        long actor = AuthzRequestScope.actorId();
        if (actor < 1 || company == null || company < 1) throw denied();
        return new Admin(actor, company);
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    private record Admin(long actor, long company) { }
    record Scope(Admin admin, EvidencePair pair, String operation) { }
}
