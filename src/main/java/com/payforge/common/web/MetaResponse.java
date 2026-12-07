package com.payforge.common.web;

import java.time.Instant;
import java.util.List;

/**
 * A record is the right shape for a DTO: immutable, and the compiler writes the
 * constructor, accessors, equals/hashCode and toString. Jackson turns it into JSON
 * using the component names.
 */
public record MetaResponse(String name, String version, List<String> activeProfiles, Instant serverTime) {
}
