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
            var registration = appointment ? null : fixture.startTradeRehearsal();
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
            try (var commands = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String command;
                while ((command = commands.readLine()) != null) {
                    if (appointment && command.startsWith("seed:")) {
                        fixture.seedAppointmentHistoryForRehearsal(java.util.UUID.fromString(command.substring(5)).toString());
                        signal(args[2], "seeded", 1);
                        continue;
                    }
                    switch (command) {
                        case "revoke" -> {
                            if (!appointment) throw new IllegalStateException("Not an appointment fixture");
                            fixture.jdbc.update("UPDATE listing_info SET owner_user_id=444 WHERE id=12");
                            signal(args[2], "revoked", 1);
                        }
                        case "approve" -> {
                            if (approved != null) throw new IllegalStateException("Fixture already approved");
                            approved = fixture.approveTradeRehearsal(registration);
                            signal(args[2], "approved", fixture.jdbc.queryForObject(
                                    "SELECT approved_ms FROM listing_signing_approval WHERE listing_id=11", Long.class));
                        }
                        case "transfer" -> {
                            fixture.completeTradeRehearsal(registration, approved);
                            signal(args[2], "transferred", 1);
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
        System.out.printf("%s:%s:%d%n", fence, event, value);
        System.out.flush();
    }
}
