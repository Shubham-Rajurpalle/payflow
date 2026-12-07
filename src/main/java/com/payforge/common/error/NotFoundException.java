package com.payforge.common.error;

/**
 * The thing asked for does not exist, or it exists but belongs to another merchant.
 * Both cases give the same 404 on purpose: answering 403 for "exists, but not yours"
 * would tell an attacker which ids are real.
 */
public class NotFoundException extends DomainException {

	public NotFoundException(String what) {
		super("not_found", what + " not found");
	}

}
