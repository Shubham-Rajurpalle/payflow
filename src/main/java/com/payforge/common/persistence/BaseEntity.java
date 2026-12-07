package com.payforge.common.persistence;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.UuidGenerator;
import org.hibernate.proxy.HibernateProxy;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import jakarta.persistence.Column;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.Version;
import lombok.Getter;

/**
 * The four columns every mutable table has: id, created_at, updated_at, version.
 *
 * {@code @MappedSuperclass} copies these mappings into each subclass's own table.
 * There is no "base_entity" table and you cannot query BaseEntity itself.
 */
@MappedSuperclass
// Lets Spring Data fill @CreatedDate / @LastModifiedDate right before insert/update.
@EntityListeners(AuditingEntityListener.class)
// Getters only. There are deliberately no setters: nothing outside may change an id or a version.
@Getter
public abstract class BaseEntity {

	// UUIDv7: the first 48 bits are the creation time in milliseconds, the rest is
	// random. New ids therefore always land at the END of the primary-key index
	// (fast inserts, like an auto-increment number) while staying unguessable and
	// being generated in the application, with no round trip to the database.
	// Style.TIME would give an old version-1 UUID, which does NOT sort by time.
	@Id
	@UuidGenerator(style = UuidGenerator.Style.VERSION_7)
	@Column(nullable = false, updatable = false)
	private UUID id;

	@CreatedDate
	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@LastModifiedDate
	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	// Optimistic locking. Every UPDATE becomes "... SET version = version + 1 WHERE
	// id = ? AND version = ?". If someone else changed the row in between, zero rows
	// match and Hibernate throws instead of silently overwriting their change.
	//
	// It is a Long and starts as null ON PURPOSE. Spring Data decides between
	// "insert" and "update" by looking at this field: null means brand new. A
	// primitive long, or "= 0L", would make every new entity look like an existing
	// one, so save() would run an extra SELECT and merge instead of a plain insert.
	@Version
	@Column(nullable = false)
	private Long version;

	// Two entity objects are "the same" when they are the same database row, i.e.
	// same class and same id. Field-by-field equality would be wrong: the same
	// payment loaded twice with different statuses is still the same payment.
	@Override
	public final boolean equals(Object other) {
		if (this == other) {
			return true;
		}
		if (other == null || persistentClass(this) != persistentClass(other)) {
			return false;
		}
		// An entity that was never saved has no id and equals nothing but itself.
		return id != null && id.equals(((BaseEntity) other).getId());
	}

	// The id is assigned only when the entity is saved. If the hash depended on it,
	// an entity put into a HashSet before saving could not be found there afterwards.
	// A constant per class is always consistent with equals().
	@Override
	public final int hashCode() {
		return persistentClass(this).hashCode();
	}

	// A lazy association hands out a Hibernate proxy: a generated subclass of the
	// entity. getClass() on a proxy is that subclass, so ask the proxy for the real class.
	private static Class<?> persistentClass(Object entity) {
		return (entity instanceof HibernateProxy proxy)
				? proxy.getHibernateLazyInitializer().getPersistentClass()
				: entity.getClass();
	}

}
