# Listing Business API v1

**统一契约入口**：[前后端接口契约 v1](contracts/README.md)。本文描述 Listing 服务间来源接口，不是普通浏览器 API。

These producer endpoints implement the frozen `domain-parallel-v1` contract. All three requests carry `contractVersion`; IDs and revisions are opaque strings. They require the current signed Auth context. A missing signature, expired freshness proof, or unavailable authorization check never falls back to `brokerId`, an old credential path, or cached permission.

## Search

`POST /listings/business/v1/search`

```json
{
  "contractVersion": "domain-parallel-v1",
  "keyword": "朝阳 两居",
  "cursor": null,
  "limit": 20
}
```

The limit defaults to 20 and is capped at 100. A successful response uses the normal `ApiResponse` envelope; `data.items` is empty when no listing matches.

```json
{
  "success": true,
  "code": "0",
  "message": "OK",
  "data": {
    "contractVersion": "domain-parallel-v1",
    "items": [
      {
        "listingRef": { "sourceSystem": "legacy-local", "sourceId": "101" },
        "revision": "0000000000000000000000000000000000000000000000000000000000000000",
        "contentHash": "0000000000000000000000000000000000000000000000000000000000000000",
        "observedAt": "2026-10-27T09:00:00Z",
        "dataMode": "UNKNOWN",
        "datasetId": "legacy-local",
        "facts": {
          "title": "小区房源 101",
          "areaSquareMetres": "89.5",
          "totalPrice": { "amount": "3200000", "currency": "CNY", "unit": "YUAN" },
          "attributes": { "layout": "2室1厅" },
          "unknownFields": ["verificationStatus"]
        }
      }
    ],
    "nextCursor": null
  }
}
```

The sample values are illustrative. A fixture provider returns `SIMULATED`; old local rows without source proof return `UNKNOWN`. Neither request fields nor model output can change `dataMode`.

The supported business source is the internal `legacy-local` listing record. The previous upstream HTTP adapter is not a supported live configuration or a fallback; its source code and archived design are retained for traceability. Listing derives the public revision and content hash from the normalized internal facts. See the [current source and cutover boundary](listing-comparison-cutover.md).

The built-in fixture belongs to the broker configured by `LISTING_SOURCE_FIXTURE_BROKER_ID` (default `1`). Broker-scoped readers outside that scope receive no matching facts; `listing.read.all` can read the whole fixture set.

## Batch read

`POST /listings/business/v1/snapshots/batch-read`

```json
{
  "contractVersion": "domain-parallel-v1",
  "refs": [
    { "listingRef": { "sourceSystem": "legacy-local", "sourceId": "101" }, "expectedRevision": "0000000000000000000000000000000000000000000000000000000000000000" },
    { "listingRef": { "sourceSystem": "legacy-local", "sourceId": "102" } }
  ]
}
```

The request accepts 1–20 references. A readable item includes its exact snapshot. An inaccessible or absent item is represented with `status: NOT_ACCESSIBLE` and no snapshot, without distinguishing absence from denied access. A supplied revision mismatch rejects the batch with HTTP 409 and `SOURCE_VERSION_CONFLICT`.

## Current-version check

`POST /listings/business/v1/snapshots/check`

```json
{
  "contractVersion": "domain-parallel-v1",
  "refs": [
    { "listingRef": { "sourceSystem": "legacy-local", "sourceId": "102" }, "expectedRevision": "1111111111111111111111111111111111111111111111111111111111111111" }
  ]
}
```

Each returned item is `CURRENT`, `STALE`, `NOT_ACCESSIBLE`, or `UNAVAILABLE`. Check results never contain listing facts. A downstream caller must stop using stale or inaccessible facts; `UNAVAILABLE` is a dependency failure and is not permission to use a fixture or old cache.

## Errors

Errors retain the `ApiResponse` envelope. Unknown contract versions are HTTP 400 / `UNSUPPORTED_CONTRACT_VERSION`; malformed input is HTTP 400 / `INVALID_ARGUMENT`; Auth rejects invalid identity with its existing 401/403 contract; an expected-revision conflict is HTTP 409 / `SOURCE_VERSION_CONFLICT`; an unavailable selected source is HTTP 503 / `DEPENDENCY_UNAVAILABLE`. An unavailable internal source never switches to another provider.
