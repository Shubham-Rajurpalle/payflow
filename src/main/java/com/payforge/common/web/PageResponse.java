package com.payforge.common.web;

import java.util.List;

/**
 * One page of a list, for cursor pagination.
 *
 * Our own small record instead of Spring's Page: Page serialises a dozen internal
 * fields (pageable, sort, totalPages...) whose JSON shape has changed between Spring
 * versions, and it needs a COUNT(*) of the whole table for "totalElements". This
 * shape is ours and stays stable.
 *
 * @param items the rows of this page
 * @param nextCursor pass it back as ?cursor= to get the next page; null on the last page.
 * Treat it as an opaque string: its contents may change.
 * @param hasMore whether another page exists
 */
public record PageResponse<T>(List<T> items, String nextCursor, boolean hasMore) {
}
