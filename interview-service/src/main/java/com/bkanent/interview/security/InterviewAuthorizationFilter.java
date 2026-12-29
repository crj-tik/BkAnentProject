package com.bkanent.interview.security;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzTransportHeaders;
import com.bkanent.common.authz.AuthzWireCodec;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.authz.InterviewOwnerGuestIngress;
import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.mcp.authz.McpAuthorizationScope;
import org.springframework.http.MediaType;
import com.bkanent.interview.config.InterviewAuthorizationProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Instant;
import java.net.URLDecoder;
import java.util.Enumeration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Verifies the Gateway-signed request locally before Interview parses or executes it. */
@Component
public class InterviewAuthorizationFilter extends OncePerRequestFilter {
    private static final String AUDIENCE = "interview-service";
    private static final Set<String> CREDENTIAL_QUERY_KEYS = Set.of(
            "ticket", "session_ticket", "participant_ticket", "access_token", "refresh_token",
            "authorization", "authz", "proof", "request_proof", "credential");
    private final InterviewAuthorizationProperties properties;
    private final Map<String, PublicKey> authorityKeys;

    public InterviewAuthorizationFilter(InterviewAuthorizationProperties properties) {
        this.properties = properties;
        properties.validate();
        this.authorityKeys = properties.verificationKeys();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !(InterviewOwnerGuestIngress.credentialInUrl(request.getRequestURI(),request.getQueryString())
                ||path.equals("/interviews")||path.startsWith("/interviews/")
                ||request.getHeader(InterviewOwnerGuestIngress.RESPOND_CREDENTIAL)!=null||isGuestNamespace(path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String rawPath=request.getRequestURI().substring(request.getContextPath().length());
        if(InterviewOwnerGuestIngress.credentialInUrl(request.getRequestURI(),request.getQueryString())){
            rejectGuest(response,403);return;
        }
        if(isGuestNamespace(rawPath)||request.getHeader(InterviewOwnerGuestIngress.RESPOND_CREDENTIAL)!=null){
            if(!isGuestNamespace(rawPath)){rejectGuest(response,403);return;}
            if(!properties.isOwnerGuestEnabled()){rejectGuest(response,404);return;}
            guest(request,response,chain,rawPath);return;
        }
        if (InterviewOwnerGuestIngress.credentialQuery(request.getQueryString()) || containsCredentialQueryKey(request.getQueryString())) {
            reject(response, AuthzErrorCode.INVALID_ARGUMENT.httpStatus());
            return;
        }
        if (!properties.isEnabled()) {
            chain.doFilter(request, response);
            return;
        }
        AuthzResponse signed;
        ReplayableBodyRequest replayable;
        try {
            String responseHeader = singleHeader(request, AuthzTransportHeaders.RESPONSE_HEADER);
            String bindingHeader = singleHeader(request, AuthzTransportHeaders.REQUEST_BINDING_HEADER);
            String token = accessToken(request);
            byte[] body = readBounded(request);
            signed = AuthzWireCodec.decodeResponse(responseHeader);
            RequestBinding binding = AuthzWireCodec.decodeBinding(bindingHeader);
            String path = request.getRequestURI().substring(request.getContextPath().length());
            List<RequestBinding.QueryParameter> query = AuthzWireCodec.parseQuery(request.getQueryString());
            AuthzWireCodec.verifyIngress(signed, binding, token, AUDIENCE, request.getMethod(), path,
                    query, body, authorityKeys, Instant.now());
            replayable = new ReplayableBodyRequest(request, body);
        } catch (AuthzException | IllegalArgumentException invalid) {
            reject(response, invalid instanceof AuthzException authz
                    ? authz.code().httpStatus() : AuthzErrorCode.AUTHENTICATION_FAILED.httpStatus());
            return;
        }
        try (InterviewAuthorizationScope.Scope ignored = InterviewAuthorizationScope.open(signed)) {
            chain.doFilter(replayable, response);
        }
    }

    private static boolean isGuestNamespace(String path){
        if(InterviewOwnerGuestIngress.externalNamespace(path))return true;
        try{return InterviewOwnerGuestIngress.externalNamespace(URLDecoder.decode(path,StandardCharsets.UTF_8));}
        catch(IllegalArgumentException invalid){return false;}
    }
    /** 服务直连亦需匹配精确入口，清除平台用户身份，独立核心再权威验真实凭证。 */
    private void guest(HttpServletRequest request,HttpServletResponse response,FilterChain chain,String rawPath)
            throws IOException,ServletException{
        noGuestCache(response);
        var entry=InterviewOwnerGuestIngress.match(request.getMethod(),rawPath);
        if(entry==null||request.getQueryString()!=null
                ||Collections.list(request.getHeaderNames()).stream().anyMatch(InterviewOwnerGuestIngress::conflictingHeader)
                ||request.getHeader("Content-Encoding")!=null||request.getUserPrincipal()!=null
                ||A2aCredentialContext.snapshot()!=null||McpAuthorizationScope.current()!=null){
            rejectGuest(response,403);return;
        }
        var creds=Collections.list(request.getHeaders(InterviewOwnerGuestIngress.RESPOND_CREDENTIAL));
        if(InterviewOwnerGuestIngress.requiresCredential(entry)){
            if(creds.size()!=1||!InterviewOwnerGuestIngress.validCredential(creds.get(0))){rejectGuest(response,401);return;}
        }else if(!creds.isEmpty()){rejectGuest(response,403);return;}
        var ids=Collections.list(request.getHeaders("X-Req-Id"));
        if(!ids.isEmpty()&&(entry!=InterviewOwnerGuestIngress.Entry.TURN||ids.size()!=1
                ||!InterviewOwnerGuestIngress.canonicalRequestId(ids.get(0)))){rejectGuest(response,400);return;}
        boolean write=entry==InterviewOwnerGuestIngress.Entry.EXCHANGE||entry==InterviewOwnerGuestIngress.Entry.TURN;
        try{
            var ct=request.getContentType()==null?null:MediaType.parseMediaType(request.getContentType());
            if(write&&(ct==null||!MediaType.APPLICATION_JSON.equalsTypeAndSubtype(ct)
                    ||ct.getCharset()!=null&&!StandardCharsets.UTF_8.equals(ct.getCharset())
                    ||Collections.list(request.getHeaders("Content-Type")).size()!=1)
                    ||!write&&request.getContentLengthLong()>0){rejectGuest(response,415);return;}
        }catch(IllegalArgumentException invalid){rejectGuest(response,415);return;}
        int limit=Math.min(properties.getMaxBodyBytes(),InterviewOwnerGuestIngress.MAX_BODY_BYTES);
        if(request.getContentLengthLong()>limit){rejectGuest(response,413);return;}
        byte[] bytes=request.getInputStream().readNBytes(limit+1);
        if(bytes.length>limit){rejectGuest(response,413);return;}
        if(!InterviewOwnerGuestIngress.validBody(entry,bytes,ids.isEmpty()?null:ids.get(0))){rejectGuest(response,400);return;}
        try(InterviewAuthorizationScope.Scope ignored=InterviewAuthorizationScope.open(null)){
            chain.doFilter(new ReplayableBodyRequest(request,bytes,true),response);
        }catch(IOException|ServletException|RuntimeException failed){
            // 只记录异常类型，禁止外部凭证进入默认错误响应或堆栈日志；已提交流保持原回执恢复。
            org.slf4j.LoggerFactory.getLogger(InterviewAuthorizationFilter.class)
                    .warn("外部访谈受限入口异常 type={}",failed.getClass().getSimpleName());
            if(!response.isCommitted())rejectGuest(response,503);
        }
    }
    private static void noGuestCache(HttpServletResponse response){
        response.setHeader("Cache-Control","no-store");response.setHeader("Referrer-Policy","no-referrer");
    }
    private static void rejectGuest(HttpServletResponse response,int status)throws IOException{
        noGuestCache(response);response.setStatus(status);response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json");
        response.getWriter().write("{\"success\":false,\"code\":\"OWNER_GUEST_INGRESS_INVALID\"}");
    }

    private static boolean containsCredentialQueryKey(String queryString) {
        if (queryString == null || queryString.isBlank()) return false;
        try {
            for (String pair : queryString.split("&", -1)) {
                String key = pair.split("=", 2)[0];
                if (CREDENTIAL_QUERY_KEYS.contains(URLDecoder.decode(key, StandardCharsets.UTF_8)
                        .toLowerCase(java.util.Locale.ROOT))) return true;
            }
            return false;
        } catch (IllegalArgumentException malformed) {
            return true;
        }
    }

    private static void reject(HttpServletResponse response, int status) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json");
        response.getWriter().write("{\"success\":false,\"code\":\"AUTHORIZATION_CONTEXT_INVALID\"}");
    }

    private byte[] readBounded(HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > properties.getMaxBodyBytes()) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        byte[] body = request.getInputStream().readNBytes(properties.getMaxBodyBytes() + 1);
        if (body.length > properties.getMaxBodyBytes()) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        return body;
    }

    private static String accessToken(HttpServletRequest request) {
        String value = singleHeader(request, "Authorization");
        if (value == null || value.isBlank()) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String token = value.regionMatches(true, 0, "Bearer ", 0, 7) ? value.substring(7).trim() : value.trim();
        if (token.isBlank()) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        return token;
    }

    private static String singleHeader(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        if (values == null || !values.hasMoreElements()) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String value = values.nextElement();
        if (values.hasMoreElements() || value == null || value.isBlank() || value.contains(",")) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
        return value;
    }

    private static final class ReplayableBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;
        private final boolean guest;
        private ReplayableBodyRequest(HttpServletRequest request,byte[] body){this(request,body,false);}
        private ReplayableBodyRequest(HttpServletRequest request,byte[] body,boolean guest){
            super(request);this.body=body.clone();this.guest=guest;
        }
        @Override public String getHeader(String name){
            return guest&&!InterviewOwnerGuestIngress.forwardHeader(name)?null:super.getHeader(name);
        }
        @Override public Enumeration<String> getHeaders(String name){
            return guest&&!InterviewOwnerGuestIngress.forwardHeader(name)?Collections.emptyEnumeration():super.getHeaders(name);
        }
        @Override public Enumeration<String> getHeaderNames(){
            if(!guest)return super.getHeaderNames();
            return Collections.enumeration(Collections.list(super.getHeaderNames()).stream().filter(InterviewOwnerGuestIngress::forwardHeader).toList());
        }

        @Override public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return input.read(); }
                @Override public boolean isFinished() { return input.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) {
                    if (listener == null) return;
                    try {
                        if (isFinished()) listener.onAllDataRead();
                        else listener.onDataAvailable();
                    } catch (IOException failure) {
                        listener.onError(failure);
                    }
                }
            };
        }

        @Override public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
