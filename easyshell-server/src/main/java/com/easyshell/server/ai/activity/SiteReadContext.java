package com.easyshell.server.ai.activity;

import java.time.Instant;

/** Constructed after account admission. Neither a host binding nor an execution identity. */
public record SiteReadContext(long actor, Origin origin, Instant asOf, String selectedHost, String selectedRef,
                              Instant turnAnchor) {
    public enum Origin { HUMAN_CHAT, USER_API }
    public enum Recipient { CHAT_MODEL, ACCOUNT_VIEW }

    public SiteReadContext(long actor, Origin origin, Instant asOf, String selectedHost, String selectedRef) {
        this(actor, origin, asOf, selectedHost, selectedRef, null);
    }

    public Recipient recipient() {
        return origin == Origin.HUMAN_CHAT ? Recipient.CHAT_MODEL : Recipient.ACCOUNT_VIEW;
    }

    // Both recipients can put these results in a shared history. There is no private projection here.
    public String scope() { return "SITE"; }
    public String projection() { return "SHARED_BUSINESS_FACTS"; }
}
