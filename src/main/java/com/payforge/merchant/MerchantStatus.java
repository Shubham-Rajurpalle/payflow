package com.payforge.merchant;

public enum MerchantStatus {

	ACTIVE,

	/** Blocked by PayForge (fraud, unpaid fees). Cannot log in or take payments. */
	SUSPENDED

}
