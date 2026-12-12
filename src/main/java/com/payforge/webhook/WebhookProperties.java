package com.payforge.webhook;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

/**
 * @param secretKey base64 of 32 random bytes: encrypts endpoint secrets in the database
 * @param allowInsecureHttp accept http:// URLs (dev and tests only; production requires https)
 * @param allowLoopback accept localhost / 127.0.0.1 (dev and tests only). Private ranges, link-local and the
 * cloud metadata address stay blocked even when this is on.
 * @param timeout total time allowed for one delivery request
 * @param retryDelays wait before retry 1, 2, 3 ...; after the last one the delivery is FAILED
 * @param lease how long a claimed delivery is hidden from other dispatchers while it is being sent
 * @param signatureTolerance how old a signed timestamp may be when a receiver verifies it
 */
@ConfigurationProperties(prefix = "payforge.webhook")
@Validated
public record WebhookProperties(@NotBlank String secretKey, @DefaultValue("false") boolean allowInsecureHttp,
		@DefaultValue("false") boolean allowLoopback, @NotNull @DefaultValue("5s") Duration timeout,
		@NotEmpty @DefaultValue({ "1m", "5m", "30m", "2h", "6h" }) List<Duration> retryDelays,
		@NotNull @DefaultValue("2m") Duration lease, @NotNull @DefaultValue("5m") Duration signatureTolerance,
		@Min(1) @DefaultValue("20") int batchSize, @Min(1) @DefaultValue("20") int maxEndpointsPerMerchant) {

	@Override
	public String toString() {
		return "WebhookProperties[secretKey=***, timeout=" + timeout + "]";
	}

}
