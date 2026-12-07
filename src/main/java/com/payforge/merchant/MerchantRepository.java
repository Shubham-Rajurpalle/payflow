package com.payforge.merchant;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data writes the implementation at startup. JpaRepository&lt;Merchant, UUID&gt;
 * already provides save, findById, delete, count, ...
 */
public interface MerchantRepository extends JpaRepository<Merchant, UUID> {

	// A "derived query": Spring Data reads the method name and generates
	// SELECT ... FROM merchants WHERE email = ?
	Optional<Merchant> findByEmail(String email);

	// SELECT 1 ... LIMIT 1: asks only "is there one?" without loading the row.
	boolean existsByEmail(String email);

}
