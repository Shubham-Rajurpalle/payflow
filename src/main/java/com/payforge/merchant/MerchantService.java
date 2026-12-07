package com.payforge.merchant;

import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.common.error.ConflictException;
import com.payforge.common.error.NotFoundException;

import lombok.RequiredArgsConstructor;

/** The merchant module's public API. Other modules call this; they never touch MerchantRepository. */
@Service
@RequiredArgsConstructor
public class MerchantService {

	private final MerchantRepository merchants;

	/**
	 * Creates a merchant. The password arrives already hashed: hashing takes ~100 ms of
	 * CPU by design, and that must not happen while a database transaction is open.
	 */
	@Transactional
	public MerchantResponse register(String email, String passwordHash, String businessName) {
		Merchant merchant = new Merchant(email, passwordHash, businessName);
		// The fast, friendly check. Two signups with the same e-mail at the same instant
		// can both pass it, so it is NOT what guarantees uniqueness ...
		if (merchants.existsByEmail(merchant.getEmail())) {
			throw emailTaken();
		}
		try {
			// ... the UNIQUE constraint is. saveAndFlush sends the INSERT now, so the
			// violation surfaces here and not later at commit, outside this try block.
			return MerchantResponse.from(merchants.saveAndFlush(merchant));
		}
		catch (DataIntegrityViolationException ex) {
			// Postgres has aborted this transaction. That is fine here because we throw,
			// and the throw rolls it back. We must never keep working in it.
			throw emailTaken();
		}
	}

	@Transactional(readOnly = true)
	public Optional<MerchantCredentials> findCredentialsByEmail(String email) {
		return merchants.findByEmail(Merchant.normalizeEmail(email))
			.map(merchant -> new MerchantCredentials(merchant.getId(), merchant.getPasswordHash(),
					merchant.isActive()));
	}

	@Transactional(readOnly = true)
	public MerchantResponse get(UUID merchantId) {
		return merchants.findById(merchantId).map(MerchantResponse::from)
			.orElseThrow(() -> new NotFoundException("Merchant"));
	}

	@Transactional(readOnly = true)
	public boolean isActive(UUID merchantId) {
		return merchants.findById(merchantId).map(Merchant::isActive).orElse(false);
	}

	/**
	 * A stand-in for the merchant that holds only its id, for setting a foreign key
	 * (new ApiKey(merchant, ...)) without running a SELECT first. Hibernate loads the
	 * real row only if someone reads another field. Must be called inside a transaction.
	 */
	public Merchant reference(UUID merchantId) {
		return merchants.getReferenceById(merchantId);
	}

	private static ConflictException emailTaken() {
		return new ConflictException("email_taken", "An account with this email already exists");
	}

}
