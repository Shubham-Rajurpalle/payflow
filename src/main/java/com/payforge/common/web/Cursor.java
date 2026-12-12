package com.payforge.common.web;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import com.payforge.common.error.ValidationException;

/**
 * Turns "the id of the last row you saw" into the opaque string clients send back.
 *
 * It is Base64 only so that clients do not start depending on the format ("it's a
 * UUID, I'll build one myself"). We can then change what a cursor contains later
 * (add a timestamp, a sort key) without breaking anyone. It is not a secret and not a
 * security boundary: the query is still scoped by merchant.
 */
public final class Cursor {

	// Sorts after every real id: "everything before this" is the first page.
	public static final UUID START = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");

	private Cursor() {
	}

	public static String encode(UUID lastSeenId) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(lastSeenId.toString().getBytes(StandardCharsets.UTF_8));
	}

	/** @return the id to continue after; {@link #START} when no cursor was given */
	public static UUID decode(String cursor) {
		if (cursor == null || cursor.isBlank()) {
			return START;
		}
		try {
			return UUID.fromString(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
		}
		catch (IllegalArgumentException ex) {
			// Both a bad Base64 string and a bad UUID end up here.
			throw new ValidationException("invalid_cursor", "cursor is not valid; use the nextCursor value as it was returned");
		}
	}

}
