package com.payforge.merchant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.payforge.common.error.ValidationException;

class MerchantTests {

	@Test
	void emailIsTrimmedAndLowerCasedSoThereIsOneSpellingPerAddress() {
		Merchant merchant = new Merchant("  Owner@Shop.COM ", "hash", " Shop ");

		assertThat(merchant.getEmail()).isEqualTo("owner@shop.com");
		assertThat(merchant.getBusinessName()).isEqualTo("Shop");
	}

	@Test
	void aNewMerchantIsActiveAndCanBeSuspendedAndReactivated() {
		Merchant merchant = new Merchant("a@b.com", "hash", "Shop");
		assertThat(merchant.isActive()).isTrue();

		merchant.suspend();
		assertThat(merchant.getStatus()).isEqualTo(MerchantStatus.SUSPENDED);
		assertThat(merchant.isActive()).isFalse();

		merchant.reactivate();
		assertThat(merchant.isActive()).isTrue();
	}

	@Test
	void requiredFieldsAreChecked() {
		assertThatThrownBy(() -> new Merchant(" ", "hash", "Shop")).isInstanceOf(ValidationException.class);
		assertThatThrownBy(() -> new Merchant("a@b.com", null, "Shop")).isInstanceOf(ValidationException.class);
		assertThatThrownBy(() -> new Merchant("a@b.com", "hash", "")).isInstanceOf(ValidationException.class);
	}

	@Test
	void anUnsavedEntityHasNoIdAndNoVersionYet() {
		Merchant merchant = new Merchant("a@b.com", "hash", "Shop");

		// Both are assigned when the entity is first saved. version == null is how
		// Spring Data recognises "new, so INSERT".
		assertThat(merchant.getId()).isNull();
		assertThat(merchant.getVersion()).isNull();
	}

}
