package com.bkanent.marketing.campaign.xiaohongshu;

import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.SchemePortResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.DetachedSocketFactory;
import org.apache.hc.client5.http.io.HttpClientConnectionOperator;
import org.apache.hc.client5.http.io.ManagedHttpClientConnection;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.config.RegistryBuilder;
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnection;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Fixed-origin HC5 exchange (LR-34). No application credentials, generic URL input, or wire logging. */
final class XiaohongshuHttpsExchange implements XiaohongshuLoginTransport.Exchange {
    private static final int MAX_STATUS_BYTES = 16 * 1024;
    private static final int MAX_MCP_BYTES = 2 * 1024 * 1024;
    private static final Pattern DNS_HOST = Pattern.compile(
            "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private static final Http1Config HTTP_LIMITS = Http1Config.custom().setMaxLineLength(8192).setMaxHeaderCount(64).build();

    private final URI origin;
    private final XiaohongshuPublicDns dns;
    private final CloseableHttpClient client;
    private final Semaphore inFlight = new Semaphore(8);
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "xiaohongshu-https-deadline");
        thread.setDaemon(true);
        return thread;
    });

    XiaohongshuHttpsExchange(String configuredOrigin) {
        origin = validateOrigin(configuredOrigin);
        dns = new XiaohongshuPublicDns(origin.getHost(), XiaohongshuPublicDns::lookupRawRecords);
        client = directClient(origin, dns, ignored -> new Socket(Proxy.NO_PROXY));
        deadlines.setRemoveOnCancelPolicy(true);
    }

    static URI validateOrigin(String value) {
        var uri = parseUri(value);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !("".equals(uri.getRawPath()) || "/".equals(uri.getRawPath()))
                || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw invalidOrigin();
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
        if (!(uri.getHost() + port).equals(uri.getRawAuthority()) || host.length() > 253 || !DNS_HOST.matcher(host).matches()
                || host.endsWith(".localhost")) {
            throw invalidOrigin();
        }
        return URI.create("https://" + host + port + "/");
    }

    private static URI parseUri(String origin) {
        try {
            return URI.create(origin == null ? "" : origin);
        } catch (IllegalArgumentException e) {
            throw invalidOrigin();
        }
    }

    private static IllegalArgumentException invalidOrigin() {
        return new IllegalArgumentException("Invalid Xiaohongshu HTTPS origin");
    }

    static HttpRoute directRoute(URI origin, HttpHost target) throws IOException {
        int originPort = origin.getPort() == -1 ? 443 : origin.getPort();
        int targetPort = target.getPort() == -1 ? 443 : target.getPort();
        if (!"https".equals(target.getSchemeName()) || !origin.getHost().equals(target.getHostName())
                || target.getAddress() != null || originPort != targetPort) {
            throw unavailable();
        }
        return new HttpRoute(new HttpHost("https", origin.getHost(), originPort), null, true);
    }

    static CloseableHttpClient directClient(URI origin, XiaohongshuPublicDns dns, DetachedSocketFactory socketFactory) {
        // Same direct socket, DNS binding and TLS approach as the isolated RAG transport.
        var manager = new PoolingHttpClientConnectionManagerBuilder() {
            @Override
            protected HttpClientConnectionOperator createConnectionOperator(SchemePortResolver ports,
                    org.apache.hc.client5.http.DnsResolver resolver, TlsSocketStrategy tls) {
                return new DefaultHttpClientConnectionOperator(socketFactory, ports, resolver,
                        RegistryBuilder.<TlsSocketStrategy>create().register("https", tls).build());
            }
        }.setDnsResolver(dns).setTlsSocketStrategy(DefaultClientTlsStrategy.createDefault())
                .setConnectionFactory(socket -> {
                    var connection = new QuietConnection();
                    if (socket != null) {
                        connection.bind(socket);
                    }
                    return connection;
                }).setMaxConnTotal(8).setMaxConnPerRoute(8)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(3)).build())
                .setDefaultSocketConfig(SocketConfig.custom().setSoTimeout(Timeout.ofSeconds(8)).build())
                .build();
        return HttpClients.custom().setConnectionManager(manager).setRoutePlanner((host, context) -> {
                    try {
                        return directRoute(origin, host);
                    } catch (IOException e) {
                        throw new org.apache.hc.core5.http.ProtocolException("XIAOHONGSHU_ROUTE_DENIED");
                    }
                }).setConnectionReuseStrategy((request, response, context) -> false)
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement().disableAuthCaching()
                .disableContentCompression().setDefaultRequestConfig(RequestConfig.custom()
                        .setAuthenticationEnabled(false).setConnectionRequestTimeout(Timeout.ofSeconds(2))
                        .setResponseTimeout(Timeout.ofSeconds(8)).build()).build();
    }

    @Override
    public XiaohongshuLoginTransport.Reply send(XiaohongshuLoginTransport.Operation operation, String body,
                                                String protocol, String session) throws IOException {
        return send(operation, body, protocol, session, java.time.Instant.now().plusSeconds(12));
    }

    @Override
    public XiaohongshuLoginTransport.Reply send(XiaohongshuLoginTransport.Operation operation, String body,
                                                String protocol, String session, java.time.Instant deadline) throws IOException {
        boolean status = operation == XiaohongshuLoginTransport.Operation.LOGIN_STATUS;
        var request = new HttpUriRequestBase(status ? "GET" : "POST",
                origin.resolve(status ? "/api/v1/login/status" : "/mcp"));
        request.setHeader("Accept", status ? "application/json" : "application/json, text/event-stream");
        request.setHeader("Accept-Encoding", "identity");
        request.setHeader("Cache-Control", "no-store");
        request.setHeader("Connection", "close");
        if (!status) {
            request.setEntity(new StringEntity(body, ContentType.APPLICATION_JSON));
            if (protocol != null) {
                request.setHeader("MCP-Protocol-Version", protocol);
            }
            if (session != null) {
                request.setHeader("Mcp-Session-Id", session);
            }
        }
        if (!inFlight.tryAcquire()) {
            throw unavailable();
        }
        try {
            var remaining = java.time.Duration.between(java.time.Instant.now(), deadline);
            if (remaining.isNegative() || remaining.isZero()) throw unavailable();
            var timer = deadlines.schedule(() -> request.cancel(), Math.min(12_000, remaining.toMillis()), TimeUnit.MILLISECONDS);
            try (var response = client.executeOpen(null, request, null)) {
                try {
                    int code = response.getCode();
                    Header[] contentTypes = response.getHeaders("Content-Type");
                    if (contentTypes.length > 1 || response.getHeaders("Content-Encoding").length > 1) {
                        throw unavailable();
                    }
                    String content = code == 200
                            ? readBody(response.getEntity(), status ? MAX_STATUS_BYTES : MAX_MCP_BYTES) : null;
                    return new XiaohongshuLoginTransport.Reply(code, contentTypes.length == 0 ? null : contentTypes[0].getValue(),
                            content, Arrays.stream(response.getHeaders("Mcp-Session-Id")).map(Header::getValue).toList());
                } finally {
                    // Abort before closing the response to avoid draining an oversized/untrusted body.
                    request.cancel();
                }
            } finally {
                timer.cancel(false);
            }
        } finally {
            inFlight.release();
        }
    }

    static String readBody(HttpEntity body, int limit) throws IOException {
        if (body == null || body.getContentLength() > limit
                || (body.getContentEncoding() != null && !"identity".equalsIgnoreCase(body.getContentEncoding()))) {
            throw unavailable();
        }
        byte[] bytes = body.getContent().readNBytes(limit + 1);
        try {
            if (bytes.length > limit) {
                throw unavailable();
            }
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static IOException unavailable() {
        return new IOException("XIAOHONGSHU_HTTPS_UNAVAILABLE");
    }

    @Override
    public void close() {
        client.close(CloseMode.IMMEDIATE);
        deadlines.shutdownNow();
        dns.close();
    }

    /** HC5's managed default logs headers/wire under DEBUG. The core connection has no such hooks. */
    private static final class QuietConnection extends DefaultBHttpClientConnection implements ManagedHttpClientConnection {
        private Socket socket;

        QuietConnection() {
            super(HTTP_LIMITS);
        }

        @Override
        public void bind(Socket socket) throws IOException {
            super.bind(socket);
            this.socket = socket;
        }

        @Override
        public void bind(javax.net.ssl.SSLSocket tls, Socket raw) throws IOException {
            super.bind(tls, raw);
            this.socket = tls;
        }

        @Override
        public Socket getSocket() {
            return socket;
        }

        @Override
        public void passivate() { } // no connection reuse

        @Override
        public void activate() { }
    }
}
