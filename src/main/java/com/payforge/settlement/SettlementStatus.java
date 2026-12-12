package com.payforge.settlement;

/** Where one expected payout stands. */
public enum SettlementStatus {

	/** We captured the money and are waiting for the bank to pay it out. */
	PENDING,
	/** The bank paid exactly what we expected; the payment is now SETTLED. */
	MATCHED,
	/** The bank paid, but a different amount. Needs a human. */
	AMOUNT_MISMATCH,
	/** We expected it (it was due) but the bank's file does not list it. Late or lost money. */
	IN_DB_ONLY,
	/** The bank paid something we have no capture for. */
	IN_FILE_ONLY

}
