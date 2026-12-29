package com.bkanent.listing.a2a;

import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.a2a.spec.AgentCapabilities;
import io.a2a.spec.AgentCard;
import io.a2a.spec.AgentExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 只发布可校验的四项动作契约；它们不是通用模型工具，更不是执行授权。 */
final class ListingComparisonContractPublication {
    private static final WorkflowContractRegistry REGISTRY = new WorkflowContractRegistry();
    private static final ObjectMapper JSON = new ObjectMapper();

    private ListingComparisonContractPublication() {}

    static AgentCard publish(AgentCard card) {
        var schema = REGISTRY.comparisonCatalog();
        var bindings = new TreeMap<String, String>();
        schema.path("x-actions").fieldNames().forEachRemaining(action ->
                bindings.put(action, REGISTRY.fingerprint("listing-agent", action, "1.0")));
        var extension = new AgentExtension("推荐、明确两套选择、本人历史读取及明确重新生成可办理；发布契约不等于执行授权", Map.of(
                "availability", "PARTIAL", "readyActions", List.of(ListingRecommendationService.ACTION,ListingComparisonPairService.ACTION,ListingComparisonPairService.READ,ListingComparisonPairService.REGENERATE), "envelopeSchemaId", WorkflowContractRegistry.SUPERVISED_ENVELOPE_SCHEMA_ID,
                "fingerprints", Map.copyOf(bindings),
                "schema", JSON.convertValue(schema, new TypeReference<Map<String, Object>>() {})), false,
                WorkflowContractRegistry.COMPARISON_EXTENSION);
        var caps = card.capabilities();
        var entries = new ArrayList<>(caps.extensions() == null ? List.<AgentExtension>of() : caps.extensions());
        entries.removeIf(item -> extension.uri().equals(item.uri()));
        entries.add(extension);
        return new AgentCard(card.name(), card.description(), card.url(), card.provider(), card.version(),
                card.documentationUrl(), new AgentCapabilities(caps.streaming(), caps.pushNotifications(),
                caps.stateTransitionHistory(), List.copyOf(entries)), card.defaultInputModes(), card.defaultOutputModes(),
                card.skills(), card.supportsAuthenticatedExtendedCard(), card.securitySchemes(), card.security(),
                card.iconUrl(), card.additionalInterfaces(), card.preferredTransport(), card.protocolVersion());
    }
}
