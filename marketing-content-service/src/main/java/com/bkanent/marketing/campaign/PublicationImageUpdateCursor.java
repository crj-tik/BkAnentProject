package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Pattern;

/** 仅编码有权范围内的查询位置；不是授权凭据，也不需要单节点缓存或加密密钥。 */
final class PublicationImageUpdateCursor {
    private static final String VERSION = "1";
    private static final Pattern TASK = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern IMAGE = Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{1,384}");
    private static final Position INDEXED_START = new Position(Phase.INDEXED, "", "");
    static final Position LEGACY_START = new Position(Phase.LEGACY, "", "");

    private PublicationImageUpdateCursor() { }

    static Position read(String after, Scope scope) {
        if (after == null) return INDEXED_START;
        if (!TOKEN.matcher(after).matches()) throw invalid();
        try {
            var fields = new String(Base64.getUrlDecoder().decode(after), StandardCharsets.US_ASCII).split("\n", -1);
            if (fields.length != 9 || !VERSION.equals(fields[0]) || !Long.toString(scope.actor()).equals(fields[1])
                    || !Long.toString(scope.department()).equals(fields[2]) || !Long.toString(scope.revision()).equals(fields[3])
                    || !Long.toString(scope.epoch()).equals(fields[4]) || !Integer.toString(scope.limit()).equals(fields[5])) throw invalid();
            var result = new Position(Phase.valueOf(fields[6]), fields[7], fields[8]);
            if (!valid(result) || !write(result, scope).equals(after)) throw invalid();
            return result;
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    static String write(Position at, Scope scope) {
        if (!valid(at)) throw invalid();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(String.join("\n", VERSION, Long.toString(scope.actor()),
                Long.toString(scope.department()), Long.toString(scope.revision()), Long.toString(scope.epoch()),
                Integer.toString(scope.limit()), at.phase().name(), at.task(), at.image()).getBytes(StandardCharsets.US_ASCII));
    }

    private static boolean valid(Position at) {
        if (at.task().isEmpty()) return at.equals(LEGACY_START);
        return TASK.matcher(at.task()).matches() && (IMAGE.matcher(at.image()).matches()
                || at.phase() == Phase.LEGACY && at.image().isEmpty());
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }

    enum Phase { INDEXED, LEGACY }
    record Scope(long actor, long department, long revision, long epoch, int limit) { }
    record Position(Phase phase, String task, String image) { }
}
