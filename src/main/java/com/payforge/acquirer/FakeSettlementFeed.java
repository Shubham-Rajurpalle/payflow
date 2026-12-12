package com.payforge.acquirer;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.payforge.acquirer.FakeAcquirer.Capture;
import com.payforge.acquirer.SettlementFileFormat.Row;

/**
 * The pretend bank's settlement file writer. From the captures it really performed it writes what a bank would pay,
 * minus its fee (2 %, at least 1 paisa), and, when asked, with the three kinds of trouble a real file has:
 *
 * <ul>
 * <li>the first capture is paid with a SHORT amount (bank and merchant disagree: AMOUNT_MISMATCH),</li>
 * <li>the second is left out entirely (the money is late: we have it IN_DB_ONLY),</li>
 * <li>one extra line for a payment we never heard of (IN_FILE_ONLY).</li>
 * </ul>
 */
@Component
@Profile({ "dev", "test", "demo" })
public class FakeSettlementFeed implements SettlementFeed {

	/** How much less the bank pays on the mismatched line. */
	static final long SHORT_BY_PAISE = 100;

	private final FakeAcquirer bank;

	private final Clock clock;

	private final boolean anomalies;

	public FakeSettlementFeed(FakeAcquirer bank, Clock clock, FakeAcquirerProperties properties) {
		this.bank = bank;
		this.clock = clock;
		this.anomalies = properties.settlementAnomalies();
	}

	/** Captures made on that (UTC) day; the three troubles are included when {@code settlement-anomalies} is on. */
	@Override
	public Optional<String> fileFor(LocalDate day) {
		List<Capture> captures = bank.captures().stream().filter(c -> c.capturedOn().equals(day)).toList();
		return captures.isEmpty() && !anomalies ? Optional.empty() : Optional.of(render(captures, anomalies));
	}

	public String fileFor(LocalDate day, boolean withAnomalies) {
		return render(bank.captures().stream().filter(c -> c.capturedOn().equals(day)).toList(), withAnomalies);
	}

	/** For tests: exactly these captures, in the order given, so counts are predictable. */
	public String fileForReferences(Collection<String> references, boolean withAnomalies) {
		List<Capture> chosen = new ArrayList<>();
		for (String reference : references) {
			bank.captures().stream().filter(c -> c.reference().equals(reference)).findFirst().ifPresent(chosen::add);
		}
		return render(chosen, withAnomalies);
	}

	LocalDate today() {
		return LocalDate.now(clock.withZone(ZoneOffset.UTC));
	}

	private static String render(List<Capture> captures, boolean withAnomalies) {
		List<Row> rows = new ArrayList<>();
		for (int i = 0; i < captures.size(); i++) {
			Capture c = captures.get(i);
			if (withAnomalies && i == 1) {
				continue; // the bank forgot to pay this one
			}
			long amount = withAnomalies && i == 0 ? Math.max(1, c.amountPaise() - SHORT_BY_PAISE) : c.amountPaise();
			rows.add(row(c.reference(), c.acquirerRef(), amount));
		}
		if (withAnomalies) {
			rows.add(row("capture:" + UUID.randomUUID(), "fake_cap_unknown", 12_345));
		}
		return SettlementFileFormat.write(rows);
	}

	private static Row row(String reference, String acquirerRef, long amount) {
		long fee = Math.max(1, Math.round(amount * 0.02));
		return new Row(reference, acquirerRef, amount, fee, amount - fee);
	}

}
