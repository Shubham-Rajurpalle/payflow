# Phase 1: domain model, schema and the state machine

## 1. What was built

The data model and its rules, with no payment API yet (that is Phase 3).

- **Four tables**, created by Liquibase: `merchants`, `api_keys`, `payments`, `payment_status_history`.
- **`BaseEntity`**: the columns every mutable table shares: a UUIDv7 `id`, `created_at`, `updated_at`, `version`.
- **`PaymentStatus`**: an enum holding the 13 states and the table of legal moves between them.
- **`Payment`**: an entity with no setters. Its status changes only through verbs (`markCaptured()` …) that check the table and append a history row.
- **`PaymentStatusHistory`**: one append-only row per status change.
- **`Merchant`** and **`ApiKey`** entities (mapping only; their behaviour is Phase 2).
- **Exceptions**: `DomainException` → `IllegalTransitionException`, `ValidationException`.
- **One public endpoint**, `GET /api/v1/payment-states`, and a dashboard screen that lets you walk the state machine.

| Piece | File |
|---|---|
| Schema | `src/main/resources/db/changelog/changes/001…004-*.yaml` |
| Shared columns | `common/persistence/BaseEntity.java` |
| Timestamps | `common/config/JpaAuditingConfig.java`, `ClockConfig.java` |
| Errors | `common/error/*.java` |
| State machine | `payment/PaymentStatus.java` |
| Payment | `payment/Payment.java`, `PaymentStatusHistory.java`, `PaymentRepository.java` |
| Published table | `payment/PaymentStateController.java`, `PaymentStateResponse.java` |
| Merchant, API key | `merchant/Merchant.java`, `auth/ApiKey.java` |

### The state machine

```
INITIATED -> PROCESSING -> AUTHORIZED -> CAPTURED -> SETTLED
    |            |             |            |
    +------------+-------------+-> FAILED   +-> REFUND_INITIATED -> REFUNDED
                               |            |        |   ^
                               +-> VOIDED   |        v   |
                                            |   PARTIALLY_REFUNDED -> SETTLED
                                            |
   CAPTURED, PARTIALLY_REFUNDED, REFUNDED, SETTLED -> DISPUTED -> DISPUTE_WON / DISPUTE_LOST
   REFUND_INITIATED -> CAPTURED   (the bank refused the refund; nothing changed)
```

Terminal (nothing may follow): `VOIDED`, `FAILED`, `DISPUTE_WON`, `DISPUTE_LOST`.

### What happens when a payment changes state

There is no HTTP endpoint for this yet, so here is the flow inside the application, as the repository tests exercise it:

```
transaction starts
  payments.findById(id)             SELECT ... FROM payments WHERE id = ?
                                    -> a "managed" Payment (Hibernate remembers what it loaded)
  payment.markCaptured()
     -> transitionTo(CAPTURED)
          status.canTransitionTo(CAPTURED)?   no  -> IllegalTransitionException, nothing changed
                                              yes -> history.add(new PaymentStatusHistory(AUTHORIZED -> CAPTURED))
                                                     this.status = CAPTURED
transaction commits -> Hibernate "flushes":
  INSERT INTO payment_status_history ...                      (cascade PERSIST from the payment)
  UPDATE payments SET status = 'CAPTURED', updated_at = ?, version = 1
         WHERE id = ? AND version = 0                         (optimistic lock check)
     0 rows updated? -> someone else changed it first -> exception, the whole transaction rolls back
```

Nobody calls `save()` in that flow. A loaded entity is watched by Hibernate, and changes are written at commit ("dirty checking").

### Request flow: `GET /api/v1/payment-states`

Browser → Vite proxy → Tomcat → security filter chain (path is on the `permitAll` list) → `PaymentStateController.states()` → for each enum constant build a `PaymentStateResponse` record → Jackson → JSON array. No database is touched: the table lives in the enum.

## 2. Annotations and classes used for the first time

### JPA / Hibernate mapping

| Name | What it does | Why here | Alternatives |
|---|---|---|---|
| `@Entity` | This class is a row of a table. | | |
| `@Table(name = "payments")` | Names the table. | The default would be the class name; being explicit keeps Java and SQL names independent. | |
| `@MappedSuperclass` | The fields of this class are mapped **into each subclass's own table**. No table of its own; cannot be queried. | Four identical columns on every table without repeating them. | `@Embeddable` (a group of columns you place as a field, e.g. `Money`); `@Inheritance` (real entity inheritance with shared or joined tables: only when you query the parent type). |
| `@Id` | The primary key. | | |
| `@UuidGenerator(style = VERSION_7)` | Hibernate generates a UUIDv7 in the application when the entity is saved. | Time-ordered, unguessable, no database round trip. See [ADR 002](../adr/002-uuidv7-primary-keys.md). | `Style.TIME` (version 1: **not** time-sortable, the reference guide's bug), `Style.RANDOM` (v4), a database sequence, a library such as uuid-creator, Postgres 18's `uuidv7()` as a column default. |
| `@Column(name, nullable, updatable, unique, length)` | Column details. `updatable = false` keeps the column out of every UPDATE. | Under `ddl-auto: validate` Hibernate checks column **existence and type**; `nullable`/`unique`/`length` are documentation here, the real constraint is in Liquibase. `updatable = false` does change behaviour: amount, currency and merchant can never be modified after insert. | |
| `@Version` | Optimistic locking: every UPDATE adds `AND version = ?` and increments it. Zero rows updated means someone else got there first, and Hibernate throws. | A backstop against lost updates for every entity, with no locks held. | Pessimistic locks (`SELECT … FOR UPDATE`): added in Phase 5 for capture/void/refund where conflicts are expected. |
| `Long version` (null for new) | Spring Data's `save()` calls `persist` (INSERT) for a new entity and `merge` (SELECT, then INSERT/UPDATE) for an existing one. With a `@Version` field it decides by "is version null?". | Known issue 4: `= 0L` makes every new entity look existing, so `save()` does a needless SELECT and returns a *different* object. | Implementing `Persistable<ID>` and writing `isNew()` yourself. |
| `@Enumerated(EnumType.STRING)` | Stores the enum's name. | The default `ORDINAL` stores the position (0, 1, 2…). Insert a new constant in the middle and every stored row silently changes meaning. | A converter (`AttributeConverter`) for custom codes. |
| `@ManyToOne(fetch = LAZY, optional = false)` | Many payments → one merchant. LAZY: a proxy holding only the id is put in the field; the merchant row is loaded on first real use. | The JPA default for `@ManyToOne` is **EAGER**: every payment load would also load its merchant. | EAGER (almost never), or store just `merchantId` (see Decisions). |
| `@JoinColumn(name = "merchant_id")` | Names the foreign-key column. | | |
| `@OneToMany(mappedBy = "payment", cascade = PERSIST)` | The collection side. `mappedBy` says the foreign key is owned by `PaymentStatusHistory.payment`. `cascade = PERSIST` inserts new history rows when the payment is saved or flushed. | A status change and its history row are saved together or not at all. | `CascadeType.ALL` (would also cascade remove/merge: history must never be deleted with a casual `remove`), or saving history from a service (can be forgotten). |
| `@OrderBy("id ASC")` | Adds `ORDER BY` when the collection is loaded. | History ids are UUIDv7, so id order is the order the rows were written. | `@OrderColumn` (a position column maintained by Hibernate). |
| `@JdbcTypeCode(SqlTypes.CHAR)` | Tells Hibernate the column is `CHAR`, not `VARCHAR`. | `currency` is `CHAR(3)`; without this, schema validation fails at startup. | Make the column `VARCHAR(3)`. |
| `@Immutable` (Hibernate) | Rows are never updated: Hibernate skips dirty checking for them. | History is append-only. | Nothing; then a bug could update a history row. |
| `@EntityListeners(AuditingEntityListener.class)` | Registers a callback class that runs before insert/update. | Fills the two fields below. | `@PrePersist` / `@PreUpdate` methods calling `Instant.now()` (what the reference did: not testable). |
| `@CreatedDate`, `@LastModifiedDate` | Spring Data sets these fields automatically. | | |
| `@EnableJpaAuditing(dateTimeProviderRef = …)`, `DateTimeProvider` | Switches auditing on and tells it where "now" comes from. | Ours reads the `Clock` bean, so the whole app has one time source that a test can replace. | Default: system clock. |
| `HibernateProxy` | The generated subclass Hibernate uses for a lazy association. | `equals`/`hashCode` must look through it, or a proxy and the real entity for the same row would be "different". | |
| `Hibernate.isInitialized(x)` | Has this proxy/collection been loaded yet? | Used in a test to *show* laziness. | |

### Lombok

| Name | Generates | Why / alternative |
|---|---|---|
| `@Getter` (on the class) | A getter per field. If you write a getter by hand (`getHistory()`), Lombok skips that one. | No `@Setter` and no `@Data` on entities: `@Data` adds setters plus field-based `equals`/`hashCode`/`toString`, which is wrong for entities (it can trigger lazy loading and breaks sets when a field changes). |
| `@NoArgsConstructor(access = PROTECTED)` | An empty constructor. | JPA requires one to build an object from a row. `protected` lets Hibernate use it while application code must use the real constructor, which enforces the rules. |

### Spring Data

| Name | What it does |
|---|---|
| `JpaRepository<Payment, UUID>` | An interface; Spring Data generates the implementation at startup: `save`, `findById`, `saveAndFlush`, `delete`, `count`, paging… |
| Derived query `findByEmail(String)` | Spring Data parses the method name and writes the query. Good for simple lookups; for anything longer use `@Query`. |

### Plain Java

| Name | Why here |
|---|---|
| `EnumMap`, `EnumSet` | Collections specialised for enum keys (an array / a bit mask inside): faster and smaller than `HashMap`/`HashSet`, iteration in declaration order. |
| `static { … }` block in an enum | Runs after all constants exist. A constant's constructor cannot refer to constants declared after it, so the table cannot be passed in as constructor arguments. |
| `Collections.unmodifiableSet/List` | Read-only views, so callers cannot edit the transition table or the history. |
| `Pattern` (`[A-Z]{3}`) | Compiled once as a constant; validates the currency code. |

### Liquibase

| Name | What it does |
|---|---|
| `databaseChangeLog` / `include` | The master file lists the change files in order. |
| `changeSet` (id + author + file) | One unit of change. Applied once, recorded with a checksum in `DATABASECHANGELOG`. Editing an applied changeSet makes the checksum differ and startup fails. |
| `createTable`, `createIndex` | Database-neutral change types. Liquibase can generate their rollback by itself. |
| `sql` + `rollback` | Raw SQL for what the free edition has no change type for (CHECK constraints). The rollback must be written by hand. |

### Tests

| Name | What it does |
|---|---|
| `@ParameterizedTest` | Runs one test method once per argument set; each run is reported separately. |
| `@MethodSource("everyPair")` | Arguments come from a static method returning a `Stream<Arguments>`. Used to generate all 169 pairs. |
| `@ValueSource(longs = …)` | Arguments are a simple list of literals. |
| `assertThatThrownBy(...).isInstanceOf(...)` | AssertJ's way to assert an exception. |
| `TransactionTemplate` | Runs a block in a transaction: the hand-written form of `@Transactional`. Lets a test open exactly the transactions it needs. |
| `PROPAGATION_REQUIRES_NEW` | Suspends the current transaction and runs in a completely separate one. Used to play "a second user" inside one test without threads. |
| `ObjectOptimisticLockingFailureException` | Spring's translation of Hibernate's "version did not match". |
| `DataIntegrityViolationException` | Spring's translation of a constraint violation (CHECK, UNIQUE, FOREIGN KEY). |

## 3. Decisions

| Decision | Why | Alternative |
|---|---|---|
| **Transition table in the enum, verbs on the entity** ("rich" model) | Illegal states cannot be produced: there is no setter to call. The rules live in one place and are tested without Spring. | Anemic model (`payment.setStatus(...)` from services): every service must remember every rule. GoF State pattern (a class per state): better when states *behave* differently; ours only differ in which moves are legal. Spring Statemachine: heavy for 13 states. |
| **History written by the entity + cascade** | "Every transition writes a history row" is guaranteed by construction, in the same transaction. | Writing the row from a service (forgettable); deriving history from outbox events later. |
| **UUIDv7 from Hibernate** | [ADR 002](../adr/002-uuidv7-primary-keys.md). Verified: 200,000 generated in a row, all version 7, all in increasing order. | uuid-creator library; database default. |
| **Timestamps from Spring Data auditing reading our `Clock`** | One time source for the whole app; testable. | `@PrePersist` + `Instant.now()`. |
| **Clock ticks in microseconds** | PostgreSQL stores microseconds. A finer Java value would come back from the database slightly different from the one saved. | Truncate in every comparison. |
| **Rules checked twice: in the constructor and as CHECK constraints** | The constructor gives a clear error early; the constraint protects against anything that bypasses the class (a script, a bug, manual SQL). | Only one of the two. |
| **`Payment` holds a `Merchant` reference across the package boundary** | The build plan asks for it, and a real foreign-key mapping lets Hibernate join when needed. Access is still only through the lazy proxy. | Store only `UUID merchantId`: stricter module boundary, and the usual choice if these ever became separate services. |
| **`IllegalTransitionException` instead of `IllegalStateException`** | The error handler (Phase 3) can map exactly this to 409 without also turning unrelated bugs into 409s. | The JDK exception (what the reference did). |
| **`merchants.password_hash` is created now** | A merchant cannot exist without credentials, and adding a NOT NULL column to a table that already has rows needs a default or a backfill. | Add it in Phase 2. |
| **No CHECK constraint on `status`** | The plan lists only amount and currency. Later phases add statuses (`CAPTURE_PENDING`, `PENDING_CONFIRMATION`), and each would need a migration to widen the list. The enum mapping already rejects unknown values on read. | Add it for full database-level safety. |
| **A public `GET /api/v1/payment-states`** | It is documentation generated from the enforced rules, with no merchant data; it also feeds the dashboard screen. | Keep the table internal. |

### Where the build plan was unclear, and what I chose

1. **A refund that the bank refuses.** The reference code sent `REFUND_INITIATED → FAILED`. That is wrong: `FAILED` means no money ever moved, but this payment was captured. Here it goes back to `CAPTURED` (or stays `PARTIALLY_REFUNDED` if an earlier refund succeeded).
2. **`REFUNDED → SETTLED`.** The plan's diagram can be read that way. A fully refunded payment has nothing left to pay out, and marking it `SETTLED` would hide that it was refunded, so `REFUNDED` only leads to `DISPUTED`. Phase 11 (settlement) is the place to revisit this.
3. **Verbs.** The plan lists six. `markRefundInitiated()` was added because the table has that state. Verbs for `SETTLED` and the dispute states arrive with Phases 11 and 12; the *states* already exist so the table is complete.

## 4. Tests (285 in total)

| Test class | Kind | What it proves |
|---|---|---|
| `PaymentStatusTests` (174) | unit | **Every one of the 169 (from, to) pairs** gives the expected answer, against a second, independent copy of the table. Terminal states are exactly the four expected; no state leads to itself or back to `INITIATED`; every state is reachable from `INITIATED`; the table cannot be modified from outside. |
| `PaymentTests` (89) | unit | **Every verb in every reachable state** (72 combinations): it succeeds exactly when the table allows it and adds exactly one history row; otherwise it throws `IllegalTransitionException` and leaves status and history untouched. Plus: creation history row, acquirer reference and failure reason stored, error code is stable, history is read-only, amount and currency rules. |
| `MerchantTests` (4) | unit | Email normalised; suspend/reactivate; required fields; a new entity has `id == null` and `version == null`. |
| `PaymentRepositoryTests` (10) | Postgres | `save()` on a new payment is an INSERT and returns the same object; ids are version 7 and sort in creation order; payment and history round-trip; the merchant is lazy; a change to a loaded payment is written at commit without `save()`; **a stale update is rejected by the version check**; the database rejects amount 0, currency `inr`, an unknown merchant and a duplicate email. |
| `PaymentStateControllerTests` (1) | full app | The endpoint is public and matches the enum. |
| `PayForgeApplicationTests` (4) | full app | The app starts, **which means Hibernate validated every entity against the Liquibase schema**; the five changeSets ran in order. |

The optimistic-lock test uses no threads: inside one transaction it loads the payment, then a `REQUIRES_NEW` transaction loads the same payment, captures it and commits; the outer transaction then tries to void its stale copy and fails at commit.

## 5. Interview questions

**1. How do you stop a payment from being refunded before it is captured?**
The status field has no setter. Each business method (`markRefundInitiated()`) calls one private `transitionTo`, which asks the enum's transition table and throws `IllegalTransitionException` (HTTP 409) on an illegal move. A parameterised test covers all 169 state pairs. That handles the rules; two *valid* requests racing each other are handled separately by locking.

**2. Why is the transition table a static map and not constructor arguments on the enum constants?**
Enum constants are constructed in order. While `CAPTURED` is being built, `SETTLED` does not exist yet, so `CAPTURED(SETTLED, …)` is an illegal forward reference. A static block runs after all constants exist. The block also checks that every constant has a row, so adding a state without rules fails at class loading.

**3. Rich vs anemic domain model?**
Anemic: entities are bags of getters and setters and all logic sits in services, so any service can set any state and the rules are duplicated. Rich: the entity exposes verbs and protects its own invariants; services coordinate (load, lock, call the bank). The practical win is that the rules are unit-testable in milliseconds and cannot be bypassed.

**4. What is optimistic locking and what does `@Version` do?**
Hibernate adds `AND version = ?` to every UPDATE and increments the column. If another transaction changed the row since we read it, zero rows match and Hibernate throws. Nothing is locked while we work, so it suits conflicts that are rare. When conflicts are expected (two captures of the same payment), take a row lock first with `SELECT … FOR UPDATE` and keep `@Version` as the backstop.

**5. Why must `version` be `null` on a new entity?**
Spring Data's `save()` chooses between `persist` and `merge`. For an entity with a wrapper-type `@Version` field, "new" means "version is null". Initialising it to `0L` makes new entities look existing: `save()` calls `merge`, which runs an extra SELECT and returns a different instance than the one you passed in.

**6. Why UUIDv7 and not auto-increment or UUIDv4?**
Auto-increment ids are guessable and leak volume (`/payments/1042` tells a competitor how many payments you have), and need the database to generate them. UUIDv4 is random: each insert hits a random page of the primary-key index, which causes page splits and cache misses on large tables. UUIDv7 starts with a millisecond timestamp, so inserts go to the end of the index like a sequence, while staying unguessable and generated in the application. Cost: 16 bytes, and the id reveals the creation time.

**7. `EnumType.STRING` or `ORDINAL`?**
Always `STRING`. `ORDINAL` stores the position; inserting or reordering a constant silently changes the meaning of existing rows. The string costs a few bytes and is readable in SQL.

**8. LAZY vs EAGER, and what is the N+1 problem?**
EAGER loads the association every time, needed or not. LAZY puts a proxy there and loads on first access, which works only while the transaction (session) is open. N+1: load 100 payments (1 query), then touch `payment.getMerchant().getName()` in a loop (100 more queries). Fix it per use case with a fetch join, an entity graph or a DTO projection, never by switching the mapping to EAGER.

**9. How should `equals` and `hashCode` be written for a JPA entity?**
By identity of the row: same class and same non-null id. Not by fields (the same row with different field values is still the same entity), and Lombok's `@Data` is wrong for that reason. When the id is generated at save time, `hashCode` must not depend on it, or an entity added to a `HashSet` before saving is lost afterwards; a constant per class is correct. The class comparison has to unwrap Hibernate proxies.

**10. Why does the migration tool own the schema instead of Hibernate?**
`ddl-auto: update` guesses, never drops or renames, cannot migrate data and is not reviewable. With Liquibase each change is a versioned, reviewed file applied once in order; `validate` then fails startup if an entity and the schema disagree. An applied changeSet is never edited (its checksum is stored); you add a new one.

## 6. Differences from the reference guides

| Reference | Here | Why |
|---|---|---|
| `@UuidGenerator(style = TIME)`, called "UUIDv7" | `style = VERSION_7` | `TIME` produces a version-1 UUID, which is not sortable by time. |
| `private Long version = 0L` | `private Long version` (null) | Known issue 4. |
| `@PrePersist`/`@PreUpdate` with `Instant.now()` | Spring Data auditing reading the `Clock` bean | Testable, one time source. |
| `throw new IllegalStateException(...)` | `IllegalTransitionException` (→ 409) | Project rule: do not map generic JDK exceptions to business statuses. |
| `@Getter @Setter` on `Merchant` | `@Getter` plus behaviour methods | Project rule: no public setters for state. |
| Public `@NoArgsConstructor` | `access = PROTECTED` | Application code must use the validating constructor. |
| `REFUND_INITIATED → FAILED` | `REFUND_INITIATED → CAPTURED` | A refused refund does not undo a capture. |
| `PARTIALLY_REFUNDED → REFUNDED` directly | Always through `REFUND_INITIATED` | Every refund is a request to the bank first. |
| No status history table | `payment_status_history`, written on every transition | Build plan requirement. |
| `payments.idempotency_key UNIQUE` (global) | Not on the payment at all | Known issue 2: keys are per merchant and live in their own table (Phase 4). |
| `amount_in_paise`, no CHECK constraints | `amount_paise` with `CHECK (> 0)`, currency `CHECK` | Build plan requirement. |
| `includeAll` in the master changelog | Explicit `include` per file | The order is visible and reviewed, not implied by file names. |
| `defaultValue` on `status`, `version`, `active` columns | No defaults | The application always supplies them; a default would hide a bug that forgot to. |
| `kyc_status`, `plan`, `merchant_roles`, `order_id`, `customer_email` columns | Not created | Added by the phase that uses them (plan → Phase 8). |
| Indexes declared in `@Table(indexes = …)` | Only in Liquibase | With `ddl-auto: validate` Hibernate never creates them; declaring them twice invites drift. |
| Packages `domain.payment`, `repository`, `exception` | `payment`, `merchant`, `auth`, `common` | Package by feature. |
