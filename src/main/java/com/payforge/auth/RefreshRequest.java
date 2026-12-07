package com.payforge.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Body of POST /auth/refresh and POST /auth/logout. */
record RefreshRequest(@NotBlank @Size(max = 200) String refreshToken) {

	@Override
	public String toString() {
		return "RefreshRequest[***]";
	}

}
