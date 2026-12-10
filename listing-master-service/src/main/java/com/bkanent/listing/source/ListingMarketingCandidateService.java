package com.bkanent.listing.source;

import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import com.bkanent.common.listing.ListingRef;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.function.Supplier;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

@Service
public class ListingMarketingCandidateService {
    private static final Set<String> FIELDS = Set.of("includeStatuses", "excludeStatuses", "marketingUse", "pageSize", "cursor", "ownListingRef");
    private static final Set<String> STATUSES = Set.of("PENDING_REVIEW", "ON_SALE", "OFFLINE", "SOLD");
    private final ListingBusinessSourceService source;
    private final byte[] key;

    public ListingMarketingCandidateService(ListingBusinessSourceService source,
            @Value("${listing.source.marketing-cursor-key:}") String configuredKey) {
        this.source = source;
        if (configuredKey.isBlank()) {
            this.key = new byte[32];
            new SecureRandom().nextBytes(this.key);
        } else {
            this.key = Base64.getDecoder().decode(configuredKey);
            if (key.length < 32) throw new IllegalArgumentException("Marketing cursor signing key must contain at least 32 bytes");
        }
    }

    public ListingMarketingCandidatePage search(JsonNode input) {
        if (input != null && input.has("ownListingRef")) throw invalid();
        return search(input, source::marketingReadScope);
    }

    /** The supplier re-verifies the user credential on both sides of the data read. */
    public ListingMarketingCandidatePage search(JsonNode input, Supplier<ListingAccessScope> verifiedScope) {
        var scope = verifiedScope.get();
        if (input == null || !input.isObject()) throw invalid();
        var fields = input.fieldNames();
        while (fields.hasNext()) if (!FIELDS.contains(fields.next())) throw invalid();
        String use = input.has("marketingUse") ? text(input.get("marketingUse"), 40) : "FOR_SALE";
        if (!Set.of("FOR_SALE", "SHOWCASE", "COMPLETED_CASE").contains(use)) throw invalid();
        if (input.has("ownListingRef")) return findOwnTradeListing(input, use, scope, verifiedScope);
        var includes = statuses(input.get("includeStatuses"));
        var excludes = statuses(input.get("excludeStatuses"));
        int pageSize = 20;
        if (input.has("pageSize")) {
            var size = input.get("pageSize");
            if (!size.isIntegralNumber() || !size.canConvertToInt() || size.intValue() < 1 || size.intValue() > 50) throw invalid();
            pageSize = size.intValue();
        }
        boolean forSale = "FOR_SALE".equals(use);
        // Do not resume a trade cursor issued against the former projected-state filter (KI-355).
        String binding = (forSale ? "candidate-v1|" : "candidate-v2|") + scope.actorId() + "|" + scope.brokerId() + "|" + scope.businessWideRead()
                + "|" + use + "|" + String.join(",", includes) + "|" + String.join(",", excludes) + "|" + pageSize;
        String cursor = input.has("cursor") ? unwrap(text(input.get("cursor"), 260), binding) : null;
        ListingMarketingCandidatePage result;
        if (forSale) {
            if ((!includes.isEmpty() && !includes.contains("ON_SALE")) || excludes.contains("ON_SALE")) {
                result = new ListingMarketingCandidatePage(List.of(), null);
            } else {
                var page = source.searchForSaleMarketingCandidates(cursor, pageSize, scope);
                result = new ListingMarketingCandidatePage(page.items().stream().map(snapshot ->
                                new ListingMarketingCandidatePage.Item(snapshot.listingRef(), "ON_SALE", use, snapshot.revision(),
                                        snapshot.observedAt().toString(), "listing-snapshot:" + snapshot.contentHash(), "ON_SALE")).toList(),
                        page.nextCursor() == null ? null : wrap(page.nextCursor(), binding));
            }
        } else {
            var page = source.searchTradeMarketingCandidates("COMPLETED_CASE".equals(use), cursor, pageSize, scope,
                    includes, excludes);
            result = new ListingMarketingCandidatePage(page.items(), page.nextCursor() == null ? null : wrap(page.nextCursor(), binding));
        }
        if (!scope.equals(verifiedScope.get())) throw ListingBusinessApiException.authenticationRequired();
        return result;
    }

    private ListingMarketingCandidatePage findOwnTradeListing(JsonNode input, String use, ListingAccessScope scope,
                                                              Supplier<ListingAccessScope> verifiedScope) {
        var node = input.get("ownListingRef");
        if (input.size() != 2 || !input.has("marketingUse") || "FOR_SALE".equals(use)
                || !node.isObject() || node.size() != 2 || !node.has("sourceSystem") || !node.has("sourceId")) {
            throw invalid();
        }
        String system = text(node.get("sourceSystem"), 32);
        String id = text(node.get("sourceId"), 19);
        if (!"legacy-local".equals(system) || !id.matches("[1-9][0-9]{0,18}")) throw invalid();
        // 续作只凭平台账号匹配本人同房；即使有全量读权，也不能用旧经纪号回退。
        var own = new ListingAccessScope(scope.actorId(), null, false);
        var item = source.checkMarketingCandidate(new ListingRef(system, id), use, own);
        if (!scope.equals(verifiedScope.get())) throw ListingBusinessApiException.authenticationRequired();
        return new ListingMarketingCandidatePage(item == null ? List.of() : List.of(item), null);
    }

    public ListingMarketingCandidatePage.Item check(ListingMarketingCandidateCheckInput input) {
        return check(input, source::marketingReadScope);
    }

    public ListingMarketingCandidatePage.Item check(ListingMarketingCandidateCheckInput input, Supplier<ListingAccessScope> verifiedScope) {
        var scope = verifiedScope.get();
        if (input == null) throw invalid();
        var current = source.checkMarketingCandidate(input.listingRef(), input.marketingUse(), scope);
        if (!scope.equals(verifiedScope.get())) throw ListingBusinessApiException.authenticationRequired();
        if (current == null) throw ListingBusinessApiException.notAccessible();
        if (!input.expectedListingVersion().equals(current.listingVersion()) || !input.expectedBasisRef().equals(current.basisRef())) {
            throw ListingBusinessApiException.sourceVersionConflict();
        }
        return current;
    }

    private static Set<String> statuses(JsonNode node) {
        if (node == null) return Set.of();
        if (!node.isArray() || node.isEmpty() || node.size() > STATUSES.size()) throw invalid();
        var result = new TreeSet<String>();
        for (var value : node) {
            String status = text(value, 30);
            if (!STATUSES.contains(status) || !result.add(status)) throw invalid();
        }
        return result;
    }

    private static String text(JsonNode value, int limit) {
        if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > limit) throw invalid();
        return value.textValue();
    }

    private String wrap(String cursor, String binding) {
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(cursor.getBytes(StandardCharsets.UTF_8));
        return payload + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature(binding, payload));
    }

    private String unwrap(String token, String binding) {
        try {
            if (!token.matches("[A-Za-z0-9_-]+[.][A-Za-z0-9_-]+")) throw invalid();
            int dot = token.indexOf('.');
            String payload = token.substring(0, dot);
            var decoder = Base64.getUrlDecoder();
            if (!MessageDigest.isEqual(signature(binding, payload), decoder.decode(token.substring(dot + 1)))) throw invalid();
            var decoded = new String(decoder.decode(payload), StandardCharsets.UTF_8);
            if (!wrap(decoded, binding).equals(token)) throw invalid();
            return decoded;
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private byte[] signature(String binding, String payload) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal((binding + "|" + payload).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException unexpected) {
            throw new IllegalStateException("Marketing cursor signing unavailable", unexpected);
        }
    }

    private static ListingBusinessApiException invalid() { return ListingBusinessApiException.invalidArgument(); }

}
