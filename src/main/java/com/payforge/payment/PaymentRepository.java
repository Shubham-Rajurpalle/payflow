package com.payforge.payment;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

/** Queries scoped by merchant, pagination and row locks are added in Phases 2 to 5. */
public interface PaymentRepository extends JpaRepository<Payment, UUID> {
}
