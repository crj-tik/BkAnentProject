package com.bkanent.customer.service;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

final class ViewingFeedbackTestClock extends Clock {
    private volatile Instant now = Instant.parse("2026-12-15T00:00:00Z");
    void set(Instant now) { this.now=now; }
    private volatile Instant next;
    void moveAfterNextRead(Instant next) { this.next=next; }
    @Override public synchronized Instant instant() {
        Instant result=now;
        if(next!=null) { now=next; next=null; }
        return result;
    }
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now,zone); }
}
