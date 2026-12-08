package com.bkanent.common.model;

import java.io.Serializable;

/** A stored generation result, not a selection, reviewed image or publication permission. */
public record MediaImageFact(String itemId, String imageUuid, long version, String sha256) implements Serializable {
}
