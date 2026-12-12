package com.payforge.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.hibernate.Hibernate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.payforge.merchant.Merchant;
import com.payforge.merchant.MerchantRepository;
import com.payforge.support.IntegrationTest;

/**
 * Tests against a real PostgreSQL (Testcontainers). They prove what a unit test
 * cannot: that the entity mapping matches the Liquibase schema, that the database
 * constraints exist, and how Hibernate behaves at commit time.
 *
 * The class is not @Transactional on purpose. A test-wide transaction would be
 * rolled back at the end and never commit, and several things tested here
 * (version checks, cascades, constraints) only happen at flush/commit. Each test
 * opens the transactions it needs with a TransactionTemplate.
 */
@IntegrationTest
class PaymentRepositoryTests {

	@Autowired
	MerchantRepository merchants;

	@Autowired
	PaymentRepository payments;

	@Autowired
	PlatformTransactionManager transactionManager;

	@Autowired
	JdbcTemplate jdbc;

	// "Run this block in a transaction; commit if it returns, roll back if it throws."
	// It is what @Transactional does for you, written out by hand.
	TransactionTemplate tx;

	// Same, but always a brand-new, independent transaction, even inside another one.
	TransactionTemplate separateTx;

	@BeforeEach
	void setUp() {
		tx = new TransactionTemplate(transactionManager);
		separateTx = new TransactionTemplate(transactionManager);
		separateTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	// A fresh merchant per test (random e-mail), so tests never depend on each other's rows.
	private Merchant savedMerchant() {
		return merchants.save(new Merchant("shop-" + UUID.randomUUID() + "@example.com", "hash", "Test Shop"));
	}

	private UUID savedPaymentIn(PaymentStatus status) {
		Merchant merchant = savedMerchant();
		Payment payment = PaymentFixtures.advance(new Payment(merchant, 49_900L, "INR", "Order #1001"), status);
		return payments.save(payment).getId();
	}

	@Test
	void savingANewPaymentInsertsItAndAssignsIdVersionAndTimestamps() {
		Payment payment = new Payment(savedMerchant(), 49_900L, "INR", "Order #1001");
		assertThat(payment.getId()).isNull();
		assertThat(payment.getVersion()).isNull();

		Payment saved = payments.save(payment);

		// Same object back means Spring Data called persist() (a plain INSERT). Had
		// it decided the entity already existed, it would have called merge(), which
		// runs a SELECT first and returns a different copy. A null version is what
		// tells it "new".
		assertThat(saved).isSameAs(payment);
		assertThat(saved.getId().version()).isEqualTo(7);
		assertThat(saved.getVersion()).isZero();
		assertThat(saved.getCreatedAt()).isNotNull().isEqualTo(saved.getUpdatedAt());
	}

	@Test
	void idsSortInTheOrderTheyWereCreated() {
		Merchant merchant = savedMerchant();
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 20; i++) {
			ids.add(payments.save(new Payment(merchant, 100L + i, "INR", null)).getId().toString());
		}

		// UUIDv7 starts with the timestamp, so sorting by id is sorting by creation
		// time. That is what keeps index inserts at the end and makes cursor
		// pagination by id possible in Phase 3.
		assertThat(ids).isSorted();
	}

	@Test
	void aPaymentAndItsHistoryComeBackFromTheDatabaseUnchanged() {
		UUID id = savedPaymentIn(PaymentStatus.AUTHORIZED);

		tx.executeWithoutResult(status -> {
			Payment loaded = payments.findById(id).orElseThrow();

			assertThat(loaded.getAmountPaise()).isEqualTo(49_900L);
			assertThat(loaded.getCurrency()).isEqualTo("INR");
			assertThat(loaded.getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
			assertThat(loaded.getAcquirerRef()).isEqualTo("acq_ref_123");
			assertThat(loaded.getDescription()).isEqualTo("Order #1001");
			// The three history rows were inserted by the cascade from the single save().
			assertThat(loaded.getHistory()).extracting(PaymentStatusHistory::getToStatus)
				.containsExactly(PaymentStatus.INITIATED, PaymentStatus.PROCESSING, PaymentStatus.AUTHORIZED);
			assertThat(loaded.getHistory()).allSatisfy(row -> assertThat(row.getCreatedAt()).isNotNull());
		});
	}

	@Test
	void theMerchantIsNotLoadedUntilItIsUsed() {
		UUID id = savedPaymentIn(PaymentStatus.INITIATED);

		tx.executeWithoutResult(status -> {
			Payment loaded = payments.findById(id).orElseThrow();

			// LAZY: Hibernate put a proxy here that knows only the id.
			assertThat(Hibernate.isInitialized(loaded.getMerchant())).isFalse();
			// Touching a real field runs the SELECT. This works only inside the transaction.
			assertThat(loaded.getMerchant().getBusinessName()).isEqualTo("Test Shop");
			assertThat(Hibernate.isInitialized(loaded.getMerchant())).isTrue();
		});
	}

	@Test
	void changingALoadedPaymentIsSavedAtCommitWithoutCallingSave() {
		UUID id = savedPaymentIn(PaymentStatus.AUTHORIZED);

		// No save() here. An entity loaded inside a transaction is "managed":
		// Hibernate compares it with what it loaded and writes the difference at
		// commit ("dirty checking"), including the new history row.
		tx.executeWithoutResult(status -> payments.findById(id).orElseThrow().markCapturePending());

		assertThat(jdbc.queryForObject("select status from payments where id = ?", String.class, id))
			.isEqualTo("CAPTURE_PENDING");
		assertThat(jdbc.queryForObject("select version from payments where id = ?", Long.class, id)).isEqualTo(1L);
		assertThat(jdbc.queryForList(
				"select to_status from payment_status_history where payment_id = ? order by id", String.class, id))
			.containsExactly("INITIATED", "PROCESSING", "AUTHORIZED", "CAPTURE_PENDING");
	}

	@Test
	void aStaleUpdateIsRejectedByTheVersionCheck() {
		UUID id = savedPaymentIn(PaymentStatus.AUTHORIZED);

		// Two "users" read the same AUTHORIZED payment. The second one starts a capture and
		// commits while the first is still working with its old copy and tries to start a void.
		assertThatThrownBy(() -> tx.executeWithoutResult(outer -> {
			Payment staleCopy = payments.findById(id).orElseThrow();

			separateTx.executeWithoutResult(inner -> payments.findById(id).orElseThrow().markCapturePending());

			// Legal according to the stale copy (AUTHORIZED -> VOID_PENDING) ...
			staleCopy.markVoidPending();
			// ... but at commit: UPDATE ... WHERE id = ? AND version = 0 matches no row.
		})).isInstanceOf(ObjectOptimisticLockingFailureException.class);

		// The capture won; the void left nothing behind (its history row was rolled back too).
		assertThat(jdbc.queryForObject("select status from payments where id = ?", String.class, id))
			.isEqualTo("CAPTURE_PENDING");
		assertThat(jdbc.queryForObject(
				"select count(*) from payment_status_history where payment_id = ? and to_status = 'VOID_PENDING'",
				Integer.class, id))
			.isZero();
	}

	@Test
	void theDatabaseItselfRejectsANonPositiveAmount() {
		UUID merchantId = savedMerchant().getId();

		// Plain SQL, going around the Payment class completely, as a script or a bug could.
		assertThatThrownBy(() -> insertPaymentRow(merchantId, 0L, "INR"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("ck_payments_amount_positive");
	}

	@Test
	void theDatabaseItselfRejectsAMalformedCurrency() {
		UUID merchantId = savedMerchant().getId();

		assertThatThrownBy(() -> insertPaymentRow(merchantId, 100L, "inr"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("ck_payments_currency_format");
	}

	@Test
	void aPaymentCannotPointAtAMerchantThatDoesNotExist() {
		assertThatThrownBy(() -> insertPaymentRow(UUID.randomUUID(), 100L, "INR"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_payments_merchant");
	}

	@Test
	void twoMerchantsCannotShareAnEmailEvenWithDifferentCase() {
		String email = "dup-" + UUID.randomUUID() + "@example.com";
		merchants.saveAndFlush(new Merchant(email, "hash", "First"));

		assertThatThrownBy(() -> merchants.saveAndFlush(new Merchant(email.toUpperCase(), "hash", "Second")))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("uq_merchants_email");
	}

	private void insertPaymentRow(UUID merchantId, long amountPaise, String currency) {
		jdbc.update("""
				insert into payments (id, merchant_id, amount_paise, currency, status, created_at, updated_at, version)
				values (?, ?, ?, ?, 'INITIATED', now(), now(), 0)
				""", UUID.randomUUID(), merchantId, amountPaise, currency);
	}

}
