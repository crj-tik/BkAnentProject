"""实际咨询、正式及临时预约：区分权限不足、有效旧回执与当前不再可售。"""
from datetime import datetime, timedelta, timezone
import json


class CaseAppointmentProbe:
    def __init__(self, request, owner, listing, listing_version, output):
        self.request = request
        self.owner = owner
        self.listing = int(listing)
        self.path = f"/listings/{listing}"
        self.version = int(listing_version.removeprefix("listing-v"))
        self.output = output
        self.inquiry_path = "/customers/70003/inquiries"
        self.planned = (datetime.now(timezone.utc) + timedelta(hours=1)).isoformat(timespec="milliseconds")
        self.formal = self.path + "/viewing-appointments"
        self.temporary = self.path + "/temporary-viewing-appointments"
        self.pending_receipts = []
        self.blocked_phases = []

    def buyer_listing(self, available):
        page = self.request("GET", "/listings/buyer/search", token=self.owner)
        detail = self.request("GET", f"/listings/buyer/{self.listing}", token=self.owner)
        assert bool(page["items"]) == available
        assert bool(detail) == available

    def inquiry(self, phase, expected=200):
        return self.request("POST", self.inquiry_path, {"listingId": self.listing,
            "requestId": f"case-boundary-inquiry-{phase}", "inquiryChannel": "OTHER",
            "inquiryContent": "隔离合成买家咨询"}, self.owner, expected)

    def command(self, path, phase):
        provenance = {"inquiryId": self.inquiry_id} if path == self.formal else {"temporaryBuyerRef": self.temporary_ref}
        return {**provenance, "expectedListingVersion": self.version, "plannedAt": self.planned,
                "requestId": "case-boundary-" + phase + ("-formal" if path == self.formal else "-temporary")}

    def open_appointments(self):
        self.buyer_listing(True)
        inquiry = self.inquiry("for-sale")
        assert inquiry["validationState"] == "CONFIRMED" and inquiry["listingId"] == self.listing
        self.inquiry_id = inquiry["id"]
        evidence = self.request("POST", "/customers/temporary-buyers", {"requestId": "case-boundary-temporary-verify",
            "name": "隔离临时买方", "telephone": "+12025550104", "contactChecked": True}, self.owner)
        assert evidence["status"] == "TEMPORARY_CONTACT_CHECKED"
        self.temporary_ref = evidence["buyerRef"]
        for path in (self.formal, self.temporary):
            data = self.command(path, "for-sale")
            receipt = self.request("POST", path, data, self.owner)
            assert receipt["originalStatus"] == "SCHEDULED" and receipt["listingId"] == self.listing
            self.pending_receipts.append((path, data, receipt))
        print("PACKAGED_CASE_APPOINTMENTS_FOR_SALE_OK", flush=True)

    def reject_other_party(self, other):
        for path in (self.formal, self.temporary):
            self.request("POST", path, self.command(path, "other-broker"), other, 403)

    def pending(self):
        self.buyer_listing(True)
        for path in (self.formal, self.temporary):
            data = self.command(path, "pending")
            receipt = self.request("POST", path, data, self.owner)
            assert receipt["originalStatus"] == "SCHEDULED" and receipt["listingId"] == self.listing
            self.pending_receipts.append((path, data, receipt))
        print("PACKAGED_CASE_APPOINTMENTS_PENDING_OK", flush=True)

    def blocked(self, phase):
        self.buyer_listing(False)
        for path in (self.formal, self.temporary):
            code = self.request("POST", path, self.command(path, phase), self.owner, 409)
            assert code == "CONTEXT_CONFLICT"
        # 显式重放已接受的命令仍是旧回执，不等于创建或复活预约。
        for path, original, receipt in self.pending_receipts:
            assert self.request("POST", path, original, self.owner) == receipt
        assert self.inquiry(phase, 409) == "CONTEXT_CONFLICT"
        self.blocked_phases.append(phase)
        print(f"PACKAGED_CASE_APPOINTMENTS_{phase.upper()}_BLOCKED", flush=True)

    def record(self):
        assert self.blocked_phases == ["approved", "completed"]
        self.output.write_text(json.dumps({"listing": self.listing, "version": self.version, "inquiry": self.inquiry_id,
            "temporaryBuyerRef": self.temporary_ref,
            "accepted": [dict(receipt, requestId=cmd["requestId"]) for _, cmd, receipt in self.pending_receipts]}))
