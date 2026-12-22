package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.model.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** 在原受保护读取上给工作台短时刷新提示，不发布草稿、决定或申请号。 */
final class DerivativeStudioRefresh {
    private static final MediaType SSE=MediaType.TEXT_EVENT_STREAM;
    private static final Pattern CURSOR=Pattern.compile("[a-f0-9]{64}");
    private static final long WAIT_MS=1800;
    private static final long STEP_MS=300;
    private final Semaphore watches=new Semaphore(12);

    static boolean accepts(String accept) {
        return accept!=null&&SSE.toString().equalsIgnoreCase(accept.trim());
    }

    ResponseEntity<Void> disabled() {
        return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).varyBy(HttpHeaders.ACCEPT).build();
    }

    ResponseEntity<?> watch(String resource,String last,Supplier<String> readCurrent) {
        try {
            return watchCurrent(resource,last,readCurrent);
        } catch(AuthzException failure) {
            return denied(failure.code());
        } catch(org.springframework.dao.DataAccessException unavailable) {
            return denied(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private ResponseEntity<?> watchCurrent(String resource,String last,Supplier<String> readCurrent) {
        var auth=AuthzRequestScope.requireCurrent().context();
        // 权威读取先限定本次请求；游标、连接上限均不代替现管理人/本人鉴权。
        String stamp=stamp(resource,auth,readCurrent.get());
        if(last!=null&&!CURSOR.matcher(last).matches())throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        if(!stamp.equals(last))return signal(stamp);
        if(!watches.tryAcquire())
            return ResponseEntity.status(503).header(HttpHeaders.RETRY_AFTER,"1").varyBy(HttpHeaders.ACCEPT)
                    .cacheControl(CacheControl.noStore()).build();
        try {
            long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
            // 同步短流不复制请求签名或会话，也不跨重连延长已有授权；每轮不持跨等待的数据库锁。
            while(System.nanoTime()<deadline) {
                try { Thread.sleep(STEP_MS); }
                catch(InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    return unchanged();
                }
                AuthzRequestScope.requireCurrent();
                String recent=stamp(resource,auth,readCurrent.get());
                if(!recent.equals(last))return signal(recent);
            }
            return unchanged();
        } finally {
            watches.release();
        }
    }

    private static String stamp(String resource,com.bkanent.common.authz.AuthorizationContext auth,String seen) {
        String value=String.join("\n","derivative-studio-refresh-v1",resource,auth.actorId(),
                Long.toString(auth.permissionRevision()),Long.toString(auth.credentialEpoch()),seen);
        return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseEntity<String> signal(String id) {
        AuthzRequestScope.requireCurrent();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).varyBy(HttpHeaders.ACCEPT).contentType(SSE)
                .body("event: supervisor.derivative.refresh_required\nid: "+id+"\ndata: {\"version\":1}\n\n");
    }

    private static ResponseEntity<ApiResponse<Void>> denied(AuthzErrorCode code) {
        // SSE 客户端也要收到真实 401/403/503，不把 JSON 错误协商成 406 或 200。
        return ResponseEntity.status(code.httpStatus()).cacheControl(CacheControl.noStore()).varyBy(HttpHeaders.ACCEPT)
                .contentType(MediaType.APPLICATION_JSON).body(ApiResponse.fail(code.name(),code.name()));
    }

    private static ResponseEntity<Void> unchanged() {
        AuthzRequestScope.requireCurrent();
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).varyBy(HttpHeaders.ACCEPT).build();
    }
}
