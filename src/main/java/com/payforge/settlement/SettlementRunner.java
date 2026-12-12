package com.payforge.settlement;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.payforge.acquirer.SettlementFeed;
import com.payforge.settlement.SettlementReconciler.BatchResult;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The nightly job: fetch yesterday's file from the bank and reconcile it. It needs a {@link SettlementFeed}; where
 * there is none (no real bank connected yet) it logs that and does nothing.
 */
@Component
@ConditionalOnProperty(name = "payforge.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
class SettlementRunner {

	private final ObjectProvider<SettlementFeed> feed;

	private final SettlementReconciler reconciler;

	private final Clock clock;

	/** 02:00 UTC every night. Overridable: payforge.settlement.cron. */
	@Scheduled(cron = "${payforge.settlement.cron:0 0 2 * * *}", zone = "UTC")
	void nightly() {
		SettlementFeed source = feed.getIfAvailable();
		if (source == null) {
			log.warn("No settlement feed is configured: nothing to reconcile");
			return;
		}
		LocalDate yesterday = LocalDate.now(clock.withZone(ZoneOffset.UTC)).minusDays(1);
		Optional<String> file = source.fileFor(yesterday);
		if (file.isEmpty()) {
			log.info("The bank has no settlement file for {} yet", yesterday);
			return;
		}
		try {
			BatchResult result = reconciler.reconcile(file.get(), yesterday);
			log.info("Nightly settlement for {}: {}", yesterday, result.status());
		}
		catch (RuntimeException ex) {
			log.error("ALERT: nightly settlement for {} failed: {}", yesterday, ex.toString());
		}
	}

}
