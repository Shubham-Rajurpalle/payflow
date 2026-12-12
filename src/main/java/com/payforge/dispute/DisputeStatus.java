package com.payforge.dispute;

/** OPEN (waiting for our evidence) -> SUBMITTED (the bank is deciding) -> WON | LOST. An unanswered OPEN becomes LOST. */
public enum DisputeStatus {

	OPEN, SUBMITTED, WON, LOST;

	public boolean isFinished() {
		return this == WON || this == LOST;
	}

}
