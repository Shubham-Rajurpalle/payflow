package com.payforge.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.payforge.common.error.ValidationException;

/**
 * SSRF protection. These use IP addresses in the URL, so no DNS is needed and the tests are the same everywhere.
 */
class UrlGuardTests {

	private static UrlGuard guard(boolean allowHttp, boolean allowLoopback) {
		return new UrlGuard(new WebhookProperties("x", allowHttp, allowLoopback, Duration.ofSeconds(5),
				List.of(Duration.ofMinutes(1)), Duration.ofMinutes(2), Duration.ofMinutes(5), 20, 20));
	}

	private final UrlGuard production = guard(false, false);

	@ParameterizedTest
	@ValueSource(strings = { "https://169.254.169.254/latest/meta-data/", // cloud metadata
			"https://127.0.0.1/", "https://localhost/", "https://[::1]/", "https://0.0.0.0/", "https://10.0.0.5/",
			"https://172.16.0.1/", "https://172.31.255.255/", "https://192.168.1.1/", "https://100.64.0.1/",
			"https://[fd00::1]/", "https://[fe80::1]/", "https://[::ffff:127.0.0.1]/", "https://[::ffff:10.1.2.3]/",
			"https://[::ffff:169.254.169.254]/", "https://[64:ff9b::7f00:1]/", "https://224.0.0.1/",
			"https://255.255.255.255/", "https://198.18.0.1/" })
	void internalAddressesAreRejected(String url) {
		assertThatThrownBy(() -> production.validate(url)).isInstanceOf(ValidationException.class)
			.hasMessageContaining("not allowed");
	}

	// Number forms of 127.0.0.1: the URL text looks harmless. Java's URI parser does not accept an all-numeric
	// host, so these stop at "needs a host name"; either way they never reach a connection.
	@ParameterizedTest
	@ValueSource(strings = { "https://2130706433/", "https://0x7f.0.0.1/", "https://017700000001/", "https://127.1/" })
	void numberFormsOfLoopbackAreRejected(String url) {
		assertThatThrownBy(() -> production.validate(url)).isInstanceOf(ValidationException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = { "http://93.184.216.34/hook", "ftp://93.184.216.34/", "file:///etc/passwd",
			"gopher://93.184.216.34/", "javascript:alert(1)", "//93.184.216.34/hook", "93.184.216.34" })
	void onlyHttpsIsAllowedInProduction(String url) {
		assertThatThrownBy(() -> production.validate(url)).isInstanceOf(ValidationException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "   ", "https://", "https:///path", "not a url", "https://exa mple.com/" })
	void garbageIsRejected(String url) {
		assertThatThrownBy(() -> production.validate(url)).isInstanceOf(ValidationException.class);
	}

	@Test
	void credentialsInTheUrlAreRejected() {
		assertThatThrownBy(() -> production.validate("https://user:secret@93.184.216.34/"))
			.isInstanceOf(ValidationException.class)
			.hasMessageContaining("user name");
	}

	@Test
	void aMissingUrlIsRejected() {
		assertThatThrownBy(() -> production.validate(null)).isInstanceOf(ValidationException.class);
	}

	@Test
	void aPublicHttpsUrlIsAccepted() {
		assertThatCode(() -> production.validate("https://93.184.216.34/hook")).doesNotThrowAnyException();
		assertThatCode(() -> production.validate("https://[2606:4700:4700::1111]:8443/hook?x=1"))
			.doesNotThrowAnyException();
	}

	@Test
	void theErrorCodeIsStable() {
		assertThatThrownBy(() -> production.validate("https://10.0.0.1/")).isInstanceOfSatisfying(
				ValidationException.class, ex -> assertThat(ex.getCode()).isEqualTo("webhook_url_invalid"));
	}

	@Test
	void developmentMayUseHttpAndLoopbackButNeverThePrivateRangesOrMetadata() {
		UrlGuard dev = guard(true, true);
		assertThatCode(() -> dev.validate("http://127.0.0.1:8080/hook")).doesNotThrowAnyException();
		assertThatCode(() -> dev.validate("http://localhost:8080/hook")).doesNotThrowAnyException();
		assertThatCode(() -> dev.validate("http://[::1]:8080/hook")).doesNotThrowAnyException();
		assertThatThrownBy(() -> dev.validate("http://169.254.169.254/")).isInstanceOf(ValidationException.class);
		assertThatThrownBy(() -> dev.validate("http://10.0.0.1/")).isInstanceOf(ValidationException.class);
		assertThatThrownBy(() -> dev.validate("http://192.168.0.10/")).isInstanceOf(ValidationException.class);
		assertThatThrownBy(() -> dev.validate("http://[::ffff:169.254.169.254]/")).isInstanceOf(ValidationException.class);
	}

}
