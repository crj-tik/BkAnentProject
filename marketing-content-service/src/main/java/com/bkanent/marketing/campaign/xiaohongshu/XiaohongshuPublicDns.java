package com.bkanent.marketing.campaign.xiaohongshu;

import org.apache.hc.client5.http.DnsResolver;

import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.InitialDirContext;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** LR-34 public-only variant; the guarded RAG resolver lives in a separate service. */
final class XiaohongshuPublicDns implements DnsResolver, AutoCloseable {
    @FunctionalInterface
    interface Records {
        List<InetAddress> lookup(String host) throws UnknownHostException;
    }

    private final String host;
    private final Records records;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "xiaohongshu-public-dns");
                thread.setDaemon(true);
                return thread;
            });

    XiaohongshuPublicDns(String host, Records records) {
        this.host = host;
        this.records = records;
    }

    @Override
    public InetAddress[] resolve(String requestedHost) throws UnknownHostException {
        return lookup(resolveCanonicalHostname(requestedHost)).toArray(InetAddress[]::new);
    }

    @Override
    public String resolveCanonicalHostname(String requestedHost) throws UnknownHostException {
        if (!host.equals(requestedHost)) {
            throw unavailable();
        }
        return host; // No second (reverse or canonical) DNS lookup.
    }

    private List<InetAddress> lookup(String host) throws UnknownHostException {
        Future<List<InetAddress>> pending;
        try {
            pending = executor.submit(() -> validate(records.lookup(host)));
        } catch (RejectedExecutionException e) {
            throw unavailable();
        }
        try {
            return pending.get(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException | TimeoutException e) {
            pending.cancel(true);
            throw unavailable();
        }
    }

    private static List<InetAddress> validate(List<InetAddress> records) throws UnknownHostException {
        List<InetAddress> addresses = List.copyOf(records);
        if (addresses.isEmpty() || addresses.stream().anyMatch(address -> !isPublic(address))) {
            throw unavailable();
        }
        // HC5 connects directly to these addresses, retaining the configured host for TLS and SNI.
        return addresses;
    }

    static List<InetAddress> lookupRawRecords(String host) throws UnknownHostException {
        Hashtable<String, String> environment = new Hashtable<>();
        environment.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
        environment.put("java.naming.provider.url", "dns:");
        environment.put("com.sun.jndi.dns.timeout.initial", "750");
        environment.put("com.sun.jndi.dns.timeout.retries", "1");
        InitialDirContext context = null;
        try {
            context = new InitialDirContext(environment);
            List<InetAddress> addresses = new ArrayList<>();
            // Request A and AAAA separately. ANY can omit results; getAllByName can hide mapped AAAA.
            addRecords(addresses, context.getAttributes(host + ".", new String[]{"A"}).get("A"), false);
            addRecords(addresses, context.getAttributes(host + ".", new String[]{"AAAA"}).get("AAAA"), true);
            return addresses;
        } catch (NamingException | IllegalArgumentException e) {
            throw unavailable();
        } finally {
            if (context != null) {
                try {
                    context.close();
                } catch (NamingException ignored) {
                    // Do not propagate resolver details.
                }
            }
        }
    }

    private static void addRecords(List<InetAddress> addresses, Attribute attribute, boolean ipv6)
            throws NamingException, UnknownHostException {
        if (attribute == null) {
            return;
        }
        NamingEnumeration<?> values = attribute.getAll();
        try {
            while (values.hasMore()) {
                addresses.add(parseRecord(String.valueOf(values.next()), ipv6));
            }
        } finally {
            values.close();
        }
    }

    static InetAddress parseRecord(String value, boolean ipv6) throws UnknownHostException {
        if (ipv6) {
            // A colon forces the JDK's literal parser; no resolver lookup is possible here.
            if (value.indexOf(':') < 0 || !value.matches("[0-9A-Fa-f:.]{2,45}")) {
                throw unavailable();
            }
            InetAddress address = InetAddress.getByName(value);
            if (!(address instanceof Inet6Address)) { // includes mapped AAAA collapsed by the JDK
                throw unavailable();
            }
            return address;
        }
        if (!value.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) {
            throw unavailable();
        }
        byte[] bytes = new byte[4];
        String[] parts = value.split("\\.");
        for (int i = 0; i < bytes.length; i++) {
            int part = Integer.parseInt(parts[i]);
            if (part > 255) {
                throw unavailable();
            }
            bytes[i] = (byte) part;
        }
        return InetAddress.getByAddress(bytes);
    }

    static boolean isPublic(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int a = bytes[0] & 255;
            int b = bytes[1] & 255;
            int c = bytes[2] & 255;
            // Conservative exclusion of IANA special-purpose and non-unicast ranges (RagEndpointPolicy).
            return !(a == 0 || a == 10 || a == 127 || a >= 224 || (a == 100 && b >= 64 && b <= 127)
                    || (a == 169 && b == 254) || (a == 172 && b >= 16 && b <= 31)
                    || (a == 192 && ((b == 0 && (c == 0 || c == 2)) || (b == 88 && c == 99) || b == 168
                    || (b == 31 && c == 196) || (b == 52 && c == 193) || (b == 175 && c == 48)))
                    || (a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100)))
                    || (a == 203 && b == 0 && c == 113));
        }
        if (!(address instanceof Inet6Address ipv6) || ipv6.getScopeId() != 0 || ipv6.getScopedInterface() != null) {
            return false;
        }
        int first = ((bytes[0] & 255) << 8) | (bytes[1] & 255);
        int second = ((bytes[2] & 255) << 8) | (bytes[3] & 255);
        return (first & 0xe000) == 0x2000 && !(first == 0x2001 && (second < 0x0200 || second == 0x0db8))
                && first != 0x2002 && !(first == 0x2620 && second == 0x004f && bytes[4] == (byte) 0x80 && bytes[5] == 0)
                && !(first == 0x3fff && (second & 0xf000) == 0);
    }

    private static UnknownHostException unavailable() {
        return new UnknownHostException("XIAOHONGSHU_DNS_UNAVAILABLE");
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
