package com.payforge.auth;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface RefreshTokenRepository extends JpaRepository<RefreshToken, UUID> {

	Optional<RefreshToken> findByTokenHash(String tokenHash);

	/**
	 * Uses up a refresh token: one UPDATE that both checks and changes. Returns 1 if the
	 * token was usable (and is now revoked), 0 otherwise.
	 *
	 * Doing "SELECT, check in Java, then UPDATE" instead would be a race: two requests with
	 * the same token could both pass the check before either writes. With a single UPDATE
	 * the database lets exactly one of them match the WHERE clause.
	 *
	 * @Modifying marks the query as a write. clearAutomatically throws away entities
	 * Hibernate already holds in memory, because this UPDATE went around them and they
	 * would now show stale values.
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			update RefreshToken t set t.revokedAt = :now
			where t.tokenHash = :tokenHash and t.revokedAt is null and t.expiresAt > :now
			""")
	int revokeIfUsable(@Param("tokenHash") String tokenHash, @Param("now") Instant now);

	/** Ends a whole session: the given token's family, on every rotation of it. */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("update RefreshToken t set t.revokedAt = :now where t.familyId = :familyId and t.revokedAt is null")
	int revokeFamily(@Param("familyId") UUID familyId, @Param("now") Instant now);

}
