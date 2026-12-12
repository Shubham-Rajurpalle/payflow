package com.payforge.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Pure unit tests: no Spring, no database, a few milliseconds. The state machine
 * is plain Java, so it can be tested exhaustively.
 */
class PaymentStatusTests {

	// The legal moves, written out a second time, independently of the enum. If
	// someone edits the table in PaymentStatus, this list must be edited too: that
	// second, deliberate step is the review of the rule change.
	private static final Set<String> LEGAL = Set.of(
			"INITIATED->PROCESSING", "INITIATED->REQUIRES_ACTION", "INITIATED->FAILED",
			"REQUIRES_ACTION->PROCESSING", "REQUIRES_ACTION->FAILED",
			"PROCESSING->AUTHORIZED", "PROCESSING->FAILED",
			"AUTHORIZED->CAPTURE_PENDING", "AUTHORIZED->VOID_PENDING", "AUTHORIZED->FAILED",
			"CAPTURE_PENDING->CAPTURED", "CAPTURE_PENDING->AUTHORIZED",
			"VOID_PENDING->VOIDED", "VOID_PENDING->AUTHORIZED",
			"CAPTURED->REFUND_INITIATED", "CAPTURED->SETTLED", "CAPTURED->DISPUTED",
			"REFUND_INITIATED->REFUNDED", "REFUND_INITIATED->PARTIALLY_REFUNDED", "REFUND_INITIATED->CAPTURED",
			"PARTIALLY_REFUNDED->REFUND_INITIATED", "PARTIALLY_REFUNDED->SETTLED", "PARTIALLY_REFUNDED->DISPUTED",
			"REFUNDED->DISPUTED",
			"SETTLED->DISPUTED", "SETTLED->REFUND_INITIATED", "REFUND_INITIATED->SETTLED",
			"DISPUTED->DISPUTE_WON", "DISPUTED->DISPUTE_LOST");

	// Every (from, to) combination: 16 x 16 = 256 cases, including X -> X.
	static Stream<Arguments> everyPair() {
		return Stream.of(PaymentStatus.values())
			.flatMap(from -> Stream.of(PaymentStatus.values()).map(to -> Arguments.of(from, to)));
	}

	@ParameterizedTest(name = "{0} -> {1}")
	@MethodSource("everyPair")
	void transitionIsAllowedExactlyWhenTheTableSaysSo(PaymentStatus from, PaymentStatus to) {
		boolean expected = LEGAL.contains(from + "->" + to);

		assertThat(from.canTransitionTo(to)).as("%s -> %s", from, to).isEqualTo(expected);
	}

	@Test
	void terminalStatesAreExactlyTheOnesWithNoWayOut() {
		Set<PaymentStatus> terminal = EnumSet.noneOf(PaymentStatus.class);
		for (PaymentStatus status : PaymentStatus.values()) {
			if (status.isTerminal()) {
				terminal.add(status);
			}
		}

		assertThat(terminal).containsExactlyInAnyOrder(PaymentStatus.VOIDED, PaymentStatus.FAILED,
				PaymentStatus.DISPUTE_WON, PaymentStatus.DISPUTE_LOST);
	}

	@Test
	void noStatusCanTransitionToItself() {
		for (PaymentStatus status : PaymentStatus.values()) {
			assertThat(status.canTransitionTo(status)).as("%s -> itself", status).isFalse();
		}
	}

	@Test
	void everyStatusIsReachableFromInitiated() {
		// Walk the graph from the start state. A status nobody can ever reach would
		// be dead code, or a sign that a row is missing from the table.
		Set<PaymentStatus> seen = EnumSet.of(PaymentStatus.INITIATED);
		Deque<PaymentStatus> toVisit = new ArrayDeque<>(seen);
		while (!toVisit.isEmpty()) {
			for (PaymentStatus next : toVisit.pop().allowedTransitions()) {
				if (seen.add(next)) {
					toVisit.push(next);
				}
			}
		}

		assertThat(seen).containsExactlyInAnyOrder(PaymentStatus.values());
	}

	@Test
	void nothingLeadsBackToInitiated() {
		for (PaymentStatus status : PaymentStatus.values()) {
			assertThat(status.canTransitionTo(PaymentStatus.INITIATED)).isFalse();
		}
	}

	@Test
	void theTransitionSetCannotBeModifiedFromOutside() {
		Set<PaymentStatus> next = PaymentStatus.CAPTURED.allowedTransitions();

		org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class,
				() -> next.add(PaymentStatus.INITIATED));
	}

}
