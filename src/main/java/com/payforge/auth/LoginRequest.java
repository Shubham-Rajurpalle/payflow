package com.payforge.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

// No @Email and no minimum length here: login must not explain what a valid
// password looks like, it only answers "right" or "wrong".
record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 200) String password) {

	@Override
	public String toString() {
		return "LoginRequest[email=" + email + "]";
	}

}
