package com.bkanent.auth.authorization;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 同一 Auth 锁内核实北京日归属和实时在岗；历史资格不产生权限。 */
final class WorkStoreDayAttribution {
    private static final int LIMIT = 128;
    private final AuthorizationRepository repository;

    WorkStoreDayAttribution(AuthorizationRepository repository) { this.repository = repository; }

    Result read(long actor, long company, Instant command, Instant observed) {
        requireDirectoryTransaction();
        LocalDate day = ListingRegistrationDayStoreReceipt.businessDate(command);
        if (command.isAfter(observed) || !day.equals(ListingRegistrationDayStoreReceipt.businessDate(observed))) {
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
        var members = membersBetween(actor, ListingRegistrationDayStoreReceipt.dayStart(day), observed, true);
        Interval prior = null, first = null, current = null;
        for (var member : members) {
            var value = classify(member, actor, company, observed);
            if (value == null) continue;
            // 有效区间左闭右开；午夜结束排在当日前，准确衔接不算重叠。
            if (prior != null && (prior.until() == null || prior.until().isAfter(value.from()))) throw unavailable();
            if (first == null && !value.from().isAfter(command)) first = value;
            if (value.until() == null || value.until().isAfter(observed)) {
                if (current != null) throw unavailable();
                current = value;
            }
            prior = value;
        }
        if (first == null || current == null) throw unavailable();
        var future = repository.jdbc().queryForObject("""
                SELECT MIN(m.valid_from) FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
                WHERE m.user_id=? AND m.status='ACTIVE' AND o.org_type='STORE' AND m.valid_from>?
                """, Timestamp.class, actor, Timestamp.from(observed));
        long until = Math.min(ListingRegistrationDayStoreReceipt.dayStart(day.plusDays(1)).getEpochSecond(),
                current.until() == null ? Long.MAX_VALUE : current.until().getEpochSecond());
        if (future != null) until = Math.min(until, future.toInstant().getEpochSecond());
        return new Result(day, first.cited(), current.cited(), until);
    }


    // 只证 2310 下实际发生日的 Auth 任职，不证明旧经纪业务编号、实际到访、现授权或经理身份。
    HistoricalDay readHistorical(long actor, long company, Instant occurred, Instant observed) {
        requireDirectoryTransaction();
        var day = ListingRegistrationDayStoreReceipt.businessDate(occurred);
        var currentDay = ListingRegistrationDayStoreReceipt.businessDate(observed);
        if (!java.time.YearMonth.from(day).isBefore(java.time.YearMonth.from(currentDay))) throw unavailable();
        return readRecordedViewing(actor,company,occurred,observed);
    }

    // 普通异常可在当天读取，只使用 Auth 已观察且可核实的门店事件，不推断未来。
    HistoricalDay readRecordedViewing(long actor,long company,Instant occurred,Instant observed) {
        requireDirectoryTransaction();
        if(occurred.isAfter(observed)) throw unavailable();
        var day=ListingRegistrationDayStoreReceipt.businessDate(occurred);
        var start=ListingRegistrationDayStoreReceipt.dayStart(day);
        var boundary=ListingRegistrationDayStoreReceipt.dayStart(day.plusDays(1));
        boolean ongoing=observed.isBefore(boundary);
        var end=ongoing?observed:boundary;
        Interval prior = null, first = null, atOccurrence = null;
        for (var member : membersBetween(actor, start, end, ongoing)) {
            var value = classify(member, actor, company, observed);
            if (value == null) continue;
            // 整日有可信重叠或其它未证记录时拒绝，即使该条晚于实际发生时刻。
            if (prior != null && (prior.until() == null || prior.until().isAfter(value.from()))) throw unavailable();
            if (first == null) first = value;
            if (!value.from().isAfter(occurred) && (value.until() == null || value.until().isAfter(occurred))) {
                atOccurrence = value;
            }
            prior = value;
        }
        // 只要当天有旧店则当日归旧；实际时刻仍需要真实在岗，不能用第一家店填补空档。
        if (first == null || atOccurrence == null) throw unavailable();
        return new HistoricalDay(day, first.cited(), atOccurrence.cited());
    }

    private void requireDirectoryTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(repository.jdbc().getDataSource())) {
            throw new IllegalStateException("日归属必须在 Auth 目录锁内核实");
        }
    }

    private List<Member> membersBetween(long actor, Instant start, Instant end, boolean inclusiveEnd) {
        // 先枚举完整候选；异公司、停用、旧行不能先被筛掉并变成假空。
        var members = repository.jdbc().query("""
                SELECT m.id,m.org_id,m.status,m.valid_from,m.valid_until,
                       o.parent_id,o.store_business_id,o.revision,o.status AS org_status,
                       c.status AS company_status,c.org_type AS company_type,c.parent_id AS root_parent
                FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
                LEFT JOIN auth_org_unit c ON c.id=o.parent_id
                WHERE m.user_id=? AND o.org_type='STORE'
                  AND (m.valid_from IS NULL OR m.valid_from%s?) AND (m.valid_until IS NULL OR m.valid_until>?)
                ORDER BY m.valid_from,m.id LIMIT ?
                """.formatted(inclusiveEnd ? "<=" : "<"), (rs, n) -> new Member(rs.getLong("id"), rs.getLong("org_id"), rs.getString("status"),
                        time(rs, "valid_from"), time(rs, "valid_until"), rs.getLong("parent_id"),
                        rs.getLong("store_business_id"), rs.getLong("revision"), rs.getString("org_status"),
                        rs.getString("company_status"), rs.getString("company_type"), rs.getObject("root_parent") == null),
                actor, Timestamp.from(end), Timestamp.from(start), LIMIT + 1);
        if (members.size() > LIMIT) throw unavailable();
        return members;
    }

    private Interval classify(Member member, long actor, long company, Instant observed) {
        List<Evidence> records = repository.jdbc().query("""
                SELECT e.*, EXISTS(SELECT 1 FROM auth_authorization_audit a
                      WHERE a.event_id=e.auth_event_id AND a.actor_id=e.operator_user_id AND a.target_type='USER'
                        AND a.target_id=e.user_id AND (
                        (e.action_code IN ('MOVE_IN','MOVE_OUT') AND a.action='ORG_MEMBER_MOVED')
                        OR (e.action_code IN ('ADD_EFFECTIVE','ADD_SCHEDULED')
                            AND a.action IN ('ORG_MEMBER_ADDED','ORG_SECONDARY_MEMBER_ADDED'))
                        OR (e.action_code IN ('END','CANCEL') AND a.action='ORG_MEMBER_ENDED'))) AS audited
                FROM auth_work_store_membership_event e WHERE e.membership_id=?
                """, (rs,n) -> new Evidence(rs.getString("event_slot"), rs.getString("action_code"), rs.getLong("user_id"),
                        rs.getLong("company_id"), rs.getLong("store_org_id"), rs.getLong("store_business_id"),
                        rs.getLong("store_org_revision"), time(rs, "valid_from"), time(rs,"planned_until"),
                        time(rs, "event_at"), rs.getBoolean("audited")), member.id());
        var open = records.stream().filter(e -> "OPEN".equals(e.slot())).findFirst().orElseThrow(WorkStoreDayAttribution::unavailable);
        var close = records.stream().filter(e -> "CLOSE".equals(e.slot())).findFirst().orElse(null);
        if (member.from() == null || !open.audited() || open.at().isAfter(observed)
                || open.actor() != actor || open.company() != company || open.org() != member.org()
                || !member.from().equals(open.from())
                || ("ADD_SCHEDULED".equals(open.action()) ? !open.at().isBefore(open.from()) : !open.at().equals(open.from()))) {
            throw unavailable();
        }
        if (close == null) {
            if (!"ACTIVE".equals(member.status()) || !Objects.equals(open.plannedUntil(), member.until())) throw unavailable();
        } else {
            if (!"ENDED".equals(member.status()) || !open.sameOrigin(close) || !close.audited()
                    || close.at().isAfter(observed) || close.at().isBefore(open.at())) throw unavailable();
            // 可证且从未生效的取消不计入任何一天；无证 ENDED 不能当取消跳过。
            if ("CANCEL".equals(close.action())) {
                if (!"ADD_SCHEDULED".equals(open.action()) || !close.at().isBefore(open.from())
                        || !Objects.equals(open.plannedUntil(), member.until())) throw unavailable();
                return null;
            }
            if (!close.at().equals(member.until()) || !close.at().isAfter(open.from())
                    || (open.plannedUntil() != null && close.at().isAfter(open.plannedUntil()))) throw unavailable();
        }
        // 组织发生改绑或停用且缺可信历时映射时只认未知；不拿当前店号改写旧归属。
        if (member.company() != company || !member.rootCompany() || !"COMPANY".equals(member.companyType())
                || !"ACTIVE".equals(member.companyStatus()) || !"ACTIVE".equals(member.orgStatus())
                || member.business() != open.business() || member.revision() != open.revision()) throw unavailable();
        return new Interval(member.from(), member.until(),
                new ListingRegistrationDayStoreReceipt.Store(member.id(), member.org(), open.business(), open.revision()));
    }

    private static Instant time(ResultSet rs, String col) throws SQLException {
        var value = rs.getTimestamp(col);
        return value == null ? null : value.toInstant();
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }

    private record Member(long id, long org, String status, Instant from, Instant until, long company,
                          long business, long revision, String orgStatus, String companyStatus,
                          String companyType, boolean rootCompany) { }
    private record Evidence(String slot, String action, long actor, long company, long org, long business, long revision,
                            Instant from, Instant plannedUntil, Instant at, boolean audited) {
        boolean sameOrigin(Evidence other) {
            return actor == other.actor && company == other.company && org == other.org && business == other.business
                    && revision == other.revision && from.equals(other.from) && Objects.equals(plannedUntil, other.plannedUntil);
        }
    }
    private record Interval(Instant from, Instant until, ListingRegistrationDayStoreReceipt.Store cited) { }
    record HistoricalDay(LocalDate day, ListingRegistrationDayStoreReceipt.Store attributed,
                         ListingRegistrationDayStoreReceipt.Store workingAtOccurrence) { }
    record Result(LocalDate day, ListingRegistrationDayStoreReceipt.Store attributed,
                  ListingRegistrationDayStoreReceipt.Store current, long until) { }
}
