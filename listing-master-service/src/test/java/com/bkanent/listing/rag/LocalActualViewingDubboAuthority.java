package com.bkanent.listing.rag;

import com.bkanent.common.rpc.ListingActualViewingRpcService;
import com.bkanent.common.rpc.ListingAppointmentHistoryRpcService;
import com.bkanent.common.rpc.ListingDirectActualViewingRpcService;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.rpc.ListingActualViewingRpcServiceImpl;
import com.bkanent.listing.rpc.ListingAppointmentHistoryRpcServiceImpl;
import com.bkanent.listing.service.ListingAppointmentLifecycleService;
import com.bkanent.listing.rpc.ListingDirectActualViewingRpcServiceImpl;
import com.bkanent.listing.service.ListingActualViewingEligibility;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Test-only, independent provider JVM. Stdin advances the signed Listing business fixture. */
public final class LocalActualViewingDubboAuthority {
    private LocalActualViewingDubboAuthority() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !java.util.Set.of("inquiry", "direct", "appointment").contains(args[3])) throw new IllegalArgumentException("fixture arguments");
        var fixture = new ListingSigningRegistrationTest();
        ServiceConfig<?> service = null;
        try {
            fixture.setUp();
            fixture.createApplications();
            fixture.registrationSetup();
            fixture.setupSigning();
            fixture.insert(12);
            boolean appointment = "appointment".equals(args[3]);
            boolean startedAfterViewing = "inquiry".equals(args[3]);
            JsonNode registration = appointment || startedAfterViewing ? null : fixture.startTradeRehearsal();
            var authorization = new ListingAuthorizationProperties();
            authorization.setAuthorityPublicKeys(Map.of("f", args[0]));
            var caller = new ListingRagProperties.TrustedCaller();
            caller.setCallerService("customer-service");
            caller.setSecret(args[1]);
            var props = new ListingRagProperties();
            props.setTrustedCallers(Map.of("customer-read-current", caller));
            var identity = new ListingRagIdentity(props,
                    new StaticListableBeanFactory().getBeanProvider(RagPrincipalRpcService.class));
            var app = new ApplicationConfig("actual-viewing-listing-fixture");
            app.setQosEnable(false);
            app.setEnableFileCache(false);
            int port;
            try (var socket = new ServerSocket(0, 1, InetAddress.getByName("::1"))) {
                port = socket.getLocalPort();
            }
            var protocol = new ProtocolConfig("dubbo", port);
            protocol.setSerialization("fastjson2ctor");
            protocol.setPreferSerialization("fastjson2ctor");
            var eligibility = new ListingActualViewingEligibility(fixture.jdbc);
            var manager = fixture.tx.getTransactionManager();
            service = switch (args[3]) {
                case "appointment" -> service(app, protocol, ListingAppointmentHistoryRpcService.class,
                        new ListingAppointmentHistoryRpcServiceImpl(identity, authorization,
                                new ListingAppointmentLifecycleService(fixture.jdbc, manager)));
                case "direct" -> service(app, protocol, ListingDirectActualViewingRpcService.class,
                        new ListingDirectActualViewingRpcServiceImpl(identity, authorization, eligibility, fixture.jdbc, manager));
                default -> service(app, protocol, ListingActualViewingRpcService.class,
                        new ListingActualViewingRpcServiceImpl(identity, authorization, eligibility, fixture.jdbc, manager));
            };
            service.export();
            var url = service.getExportedUrls().stream().filter(item -> "dubbo".equals(item.getProtocol()))
                    .findFirst().orElseThrow();
            if (!isLoopback(url.getHost()) || !isLoopback(url.getParameter("bind.ip"))
                    || url.getPort() != port) throw new IllegalStateException("Fixture must bind only to loopback");
            signal(args[2], "ready", url.getPort());

            JsonNode approved = null;
            Long priorMonthApproved=null;
            try (var commands = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String command;
                while ((command = commands.readLine()) != null) {
                    if (appointment && command.startsWith("seed:")) {
                        fixture.seedAppointmentHistoryForRehearsal(java.util.UUID.fromString(command.substring(5)).toString());
                        signal(args[2], "seeded", 1);
                        continue;
                    }
                    if (startedAfterViewing && command.startsWith("start-signing:")) {
                        if (registration != null) throw new IllegalStateException("Signing already registered");
                        String[] viewing = command.split(":", -1);
                        if (viewing.length != 4) throw new IllegalArgumentException("Missing actual-viewing facts");
                        registration = fixture.startViewingTradeRehearsal(Long.parseLong(viewing[1]),
                                Long.parseLong(viewing[2]), java.time.Instant.ofEpochMilli(Long.parseLong(viewing[3])));
                        signal(args[2], "started", registration.path("signingId").asText());
                        continue;
                    }
                    switch (command) {
                        case "revoke" -> {
                            if (!appointment) throw new IllegalStateException("Not an appointment fixture");
                            fixture.jdbc.update("UPDATE listing_info SET owner_user_id=444 WHERE id=12");
                            signal(args[2], "revoked", 1);
                        }
                        case "approve" -> {
                            if (registration == null || approved != null) {
                                throw new IllegalStateException("Approval requires one pending signing");
                            }
                            approved = fixture.approveTradeRehearsal(registration);
                            signal(args[2], "approved", fixture.jdbc.queryForObject(
                                    "SELECT approved_ms FROM listing_signing_approval WHERE listing_id=11", Long.class));
                        }
                        case "approve-at-beijing-boundary" -> {
                            if (!"direct".equals(args[3]) || registration==null || approved!=null)
                                throw new IllegalStateException("新建临客时间边界专测");
                            approved=fixture.approveTradeRehearsal(registration);
                            // 独立合成库的唯一批准行按北京昨日最后一毫秒设置；不修改任何业务/生产时间。
                            long cutoff=java.time.Instant.now().atZone(java.time.ZoneId.of("Asia/Shanghai"))
                                .toLocalDate().atStartOfDay(java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
                            if(fixture.jdbc.update("UPDATE listing_signing_approval SET approved_ms=? WHERE listing_id=11",cutoff-1)!=1)
                                throw new IllegalStateException("缺少本房唯一批准");
                            signal(args[2],"boundary",cutoff);
                        }
                        case "approve-prior-month-history" -> {
                            if(!"direct".equals(args[3])||registration==null||approved!=null)
                                throw new IllegalStateException("历史月独立合成专测");
                            approved=fixture.approveTradeRehearsal(registration);
                            priorMonthApproved=java.time.YearMonth.now(java.time.ZoneId.of("Asia/Shanghai")).minusMonths(1)
                                .atDay(2).atTime(10,0).atZone(java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
                            if(fixture.jdbc.update("UPDATE listing_signing_approval SET approved_ms=? WHERE listing_id=11",priorMonthApproved)!=1)
                                throw new IllegalStateException("缺少准确合成原批准");
                            signal(args[2],"prior-approved",priorMonthApproved);
                        }
                        case "terminate-prior-month-history" -> {
                            if(!"direct".equals(args[3])||registration==null||approved==null||priorMonthApproved==null)
                                throw new IllegalStateException("历史月需先原批准");
                            fixture.terminateTradeRehearsal(registration,approved);
                            long ended=priorMonthApproved+2L*24*60*60*1000;
                            if(fixture.jdbc.update("UPDATE listing_transfer_termination SET terminated_ms=? WHERE listing_id=11",ended)!=1)
                                throw new IllegalStateException("缺少准确合成原终止");
                            signal(args[2],"prior-ended",ended);
                        }
                        case "terminate" -> {
                            if (!"direct".equals(args[3]) || registration==null || approved==null)
                                throw new IllegalStateException("临客专测必须先批准");
                            signal(args[2],"terminated",fixture.terminateTradeRehearsal(registration,approved));
                        }
                        case "relist" -> {
                            if (!"direct".equals(args[3]))throw new IllegalStateException("仅临客独立专测");
                            signal(args[2],"relisted",fixture.relistTradeRehearsal());
                        }
                        case "transfer" -> {
                            if (approved == null) throw new IllegalStateException("Transfer requires approval");
                            if (startedAfterViewing) {
                                var transferredAt = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
                                var completed = fixture.completeTradeRehearsal(registration, approved, transferredAt.toString());
                                signal(args[2], "transferred", completed.path("completionId").asText());
                            } else {
                                fixture.completeTradeRehearsal(registration, approved);
                                signal(args[2], "transferred", 1);
                            }
                        }
                        case "stop" -> { return; }
                        default -> throw new IllegalArgumentException("Unknown fixture operation");
                    }
                }
            }
        } finally {
            try {
                if (service != null) {
                    service.unexport();
                    service.getScopeModel().getApplicationModel().destroy();
                }
            } finally {
                fixture.close();
            }
        }
    }

    private static <T> ServiceConfig<T> service(ApplicationConfig app, ProtocolConfig protocol, Class<T> type, T target) {
        var service = new ServiceConfig<T>();
        service.setApplication(app);
        service.setRegistry(new RegistryConfig("N/A"));
        service.setProtocol(protocol);
        service.setScope("remote");
        service.setInterface(type);
        service.setRef(target);
        return service;
    }

    private static boolean isLoopback(String address) throws java.net.UnknownHostException {
        return address != null && !address.isBlank() && InetAddress.getByName(address).isLoopbackAddress();
    }

    private static void signal(String fence, String event, long value) {
        signal(fence, event, Long.toString(value));
    }

    private static void signal(String fence, String event, String value) {
        System.out.printf("%s:%s:%s%n", fence, event, value);
        System.out.flush();
    }
}
