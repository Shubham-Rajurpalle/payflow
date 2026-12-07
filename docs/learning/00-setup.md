# Phase 0: project setup

## 1. What was built

An empty but complete application: it starts, connects to PostgreSQL, Redis and Kafka, runs the migration tool, reports its health, locks every endpoint by default, and has a small dashboard page that shows all of this. There are no payment features yet. The point of Phase 0 is that every later phase adds a feature to something that already builds, tests and runs the same way on a laptop and in CI.

| Piece | File |
|---|---|
| Build | `pom.xml`, `mvnw`, `.mvn/` |
| Local infrastructure | `compose.yaml` |
| Configuration | `src/main/resources/application.yaml` + `-dev`, `-test`, `-prod` |
| Entry point | `PayForgeApplication.java` |
| Security | `auth/SecurityConfig.java` |
| First endpoint | `common/web/MetaController.java`, `MetaResponse.java` |
| Shared beans | `common/config/ClockConfig.java` |
| Migrations | `db/changelog/db.changelog-master.yaml` (empty list for now) |
| Test setup | `src/test/java/com/payforge/support/` |
| CI | `.github/workflows/ci.yml` |
| Dashboard | `dashboard/` |

### How the app starts (dev profile)

1. `main()` sets the JVM time zone to UTC, then calls `SpringApplication.run`.
2. Spring Boot reads `application.yaml`, then `application-dev.yaml` on top (no profile was set, so the default `dev` applies).
3. The **Docker Compose module** sees `spring.docker.compose.enabled=true`, runs `docker compose up` for `compose.yaml`, waits for the health checks, then reads each container's image and published port and creates *connection details* beans (JDBC URL, Redis host/port, Kafka bootstrap servers).
4. Auto-configuration builds a connection pool (HikariCP) from those details.
5. **Liquibase runs first**, then Hibernate starts and validates entities against the tables (`ddl-auto: validate`). Order matters: the schema must exist before it is checked.
6. Tomcat starts on port 8080 with the security filter chain in front of every request.

### How a request flows: `GET /api/v1/meta`

```
Browser (localhost:5173)
  -> Vite dev server            proxies /api and /actuator to localhost:8080
  -> Tomcat                     accepts the HTTP connection
  -> Spring Security filter chain
        no session lookup (stateless), CSRF filter off
        AuthorizationFilter: "/api/v1/meta" + GET matches a permitAll rule -> continue
  -> DispatcherServlet          finds the handler for GET /api/v1/meta
  -> MetaController.meta()      returns a MetaResponse record
  -> Jackson 3                  record -> JSON
  <- 200 {"name":"payforge","version":"0.0.1-SNAPSHOT","activeProfiles":["dev"],...}
```

`GET /api/v1/payments` stops at the AuthorizationFilter: it matches `anyRequest().authenticated()`, there is no authentication, so the entry point answers **401** and the DispatcherServlet is never reached.

## 2. Annotations and classes used for the first time

### Application and configuration

| Name | What it does | Why here | Alternatives |
|---|---|---|---|
| `@SpringBootApplication` | Three in one: `@SpringBootConfiguration` (this class can declare beans), `@EnableAutoConfiguration` (configure what is on the classpath), `@ComponentScan` (find our beans in this package and below). | One annotation on the class in the root package `com.payforge`, so the scan covers every feature package. | Writing the three separately to exclude or narrow something. Not needed. |
| `SpringApplication.run` | Creates the application context, runs auto-configuration, starts the web server. | Standard entry point. | `SpringApplicationBuilder` for custom startup. |
| `@Configuration` | Marks a class whose `@Bean` methods produce beans. | `SecurityConfig`, `ClockConfig`. | `@Component` on the class itself, but only for classes we own. |
| `@Bean` | The method's return value becomes a bean. | For classes we do not own (`SecurityFilterChain`, `Clock`), where we cannot put `@Component` on them. | `@Component` + scanning, for our own classes. |
| `@Value("${...}")` | Injects one property. | One value (`spring.application.name`) in one place. | `@ConfigurationProperties` for a group of related settings: typed and validated. We switch to that when a feature has several settings (JWT in Phase 2). |
| `ObjectProvider<T>` | A lazy, optional handle to a bean. `getIfAvailable()` returns null if the bean does not exist. | `BuildProperties` exists only when the build generated `build-info.properties`. | `Optional<T>` parameter (works, but IDEs warn), or `@Autowired(required = false)` (needs field/setter injection). |
| `Environment` | Read access to profiles and properties. | To report which profile is in effect. | `@Value("${spring.profiles.active}")`, which is empty when the default profile is used. |
| `Clock` | Source of the current time. | Injected so tests can freeze time. Important later for token expiry and webhook timestamp windows. | Calling `Instant.now()` directly: impossible to test time-dependent rules reliably. |

### Web

| Name | What it does | Why here | Alternatives |
|---|---|---|---|
| `@RestController` | `@Controller` + `@ResponseBody`: return values are written as the response body (JSON), not treated as view names. | Every API class. | `@Controller` + `@ResponseBody` on each method. |
| `@RequestMapping("/api/v1/meta")` | Common path prefix for the class. | The version is in the path from day one, so a breaking change can ship as `/v2`. | Version in a header or media type: cleaner URLs, harder to try with a browser or curl. |
| `@GetMapping` | Maps HTTP GET. Shorthand for `@RequestMapping(method = GET)`. | | |
| `record MetaResponse` | Immutable data class: the compiler writes constructor, accessors, `equals`, `hashCode`, `toString`. | DTOs are records by project rule. | Lombok `@Value` class (more to explain), or a normal class with getters. |

### Security

| Name | What it does | Why here | Alternatives |
|---|---|---|---|
| `SecurityFilterChain` | The ordered list of security filters for matching requests. Declared as a bean; Boot registers it in front of the servlet. | The current way since Spring Security 5.7. | `WebSecurityConfigurerAdapter` (what old tutorials show): removed in Security 6. |
| `HttpSecurity` | Builder for a chain. Each call (`csrf`, `sessionManagement`, `authorizeHttpRequests`) configures one filter. | | |
| `csrf(AbstractHttpConfigurer::disable)` | Removes the CSRF filter. | CSRF works by tricking a browser into sending a request with the cookies it attaches automatically. We never authenticate with cookies; an `Authorization` header is not attached automatically. | Keep CSRF on if a session cookie is ever used for auth. |
| `SessionCreationPolicy.STATELESS` | Spring Security never creates or reads an `HttpSession`. | Every request carries its credentials, so any instance can serve any request. No shared session store needed to scale out. | `IF_REQUIRED` (default) for server-rendered apps with login sessions. |
| `authorizeHttpRequests` + `requestMatchers(...).permitAll()` + `anyRequest().authenticated()` | Ordered rules, first match wins. | **Deny by default**: a new endpoint is private unless it is added to the allow-list. Forgetting a rule fails safe. | `anyRequest().permitAll()` with selected protected paths: a forgotten rule leaks an endpoint. |
| `HttpStatusEntryPoint(UNAUTHORIZED)` | What to answer when an anonymous caller hits a protected path. | Without it the answer is 403. 401 = "not authenticated", 403 = "authenticated but not allowed". | A custom entry point that writes a `ProblemDetail` body. Phase 2 does that. |
| `UserDetailsService` bean | Looks up a user by name. Ours knows no users. | If no such bean exists, Boot creates a user named `user` with a random password and prints it in the log. Declaring any `UserDetailsService` switches that off. | Excluding `UserDetailsServiceAutoConfiguration`. A bean is clearer and Phase 2 replaces it anyway. |

### Tests

| Name | What it does | Why here | Alternatives |
|---|---|---|---|
| `@SpringBootTest` | Starts the whole application context for the test. | Phase 0 acceptance is "the app starts", so we need the real thing. | Slice tests (`@WebMvcTest`, `@DataJpaTest`): faster, load only one layer. Used in later phases. |
| `@AutoConfigureMockMvc` | Provides `MockMvc`/`MockMvcTester`: sends requests through the real filter chain and DispatcherServlet **without** opening a network port. | Fast, and security filters are included. | `webEnvironment = RANDOM_PORT` + `RestTestClient`: a real HTTP round trip, slower. |
| `MockMvcTester` | AssertJ-style wrapper over MockMvc: `assertThat(mvc.get().uri(...)).hasStatusOk()`. | One assertion style (AssertJ) everywhere. | Classic `mockMvc.perform(...).andExpect(...)` with Hamcrest matchers. |
| `@ActiveProfiles("test")` | Activates the `test` profile for the test context. | Keeps dev-only settings (Docker Compose, SQL logging) out of tests. | A system property in the Maven config: invisible when a test runs from the IDE. |
| `@TestConfiguration(proxyBeanMethods = false)` | Extra beans for tests only; not picked up by component scanning. `proxyBeanMethods = false` skips the CGLIB subclass because the bean methods do not call each other. | Holds the container beans. | Static `@Container` fields with `@Testcontainers`: one set of containers per test class instead of per context. |
| `@ServiceConnection` | Boot asks the running container for host and port and builds the connection from that, overriding any property. | No URLs to keep in sync, random ports, no clashes. | `@DynamicPropertySource` (the older way): you map each property by hand. |
| `@Import(TestcontainersConfiguration.class)` | Adds that configuration to the test context. | | |
| `@IntegrationTest` (ours) | A **meta-annotation** bundling the four above. `@Target(TYPE)` = may be put on classes; `@Retention(RUNTIME)` = still visible to reflection at run time, which is how Spring and JUnit find it. | All integration tests share one identical configuration, so Spring's context cache starts the app and containers **once** for the whole test run. | An abstract base class: works, but uses up the single `extends`. |
| `PostgreSQLContainer`, `KafkaContainer`, `GenericContainer` | Testcontainers classes that start a Docker container and wait until it is ready. | Tests run against the same database engine as production. | H2 in-memory database: fast, but its SQL dialect differs (no `ON CONFLICT`, no `SKIP LOCKED`, no JSONB), and those are exactly the features PayForge depends on. |

### Build

| Name | What it does |
|---|---|
| `spring-boot-starter-parent` | Parent POM: pins the version of every managed dependency and configures plugins. That is why most dependencies have no `<version>`. |
| Starter (`spring-boot-starter-*`) | A dependency that pulls in a tested set of libraries plus the auto-configuration for them. |
| `<scope>runtime</scope>` | Needed to run, not to compile (the Postgres driver: our code only uses the JDBC interfaces). |
| `<scope>test</scope>` | Only on the test classpath; never in the production jar. |
| `<optional>true</optional>` | Not passed on to projects that depend on this one. (Separately, the Boot Maven plugin leaves the Docker Compose module and Lombok out of the production jar.) |
| `spring-boot-maven-plugin` | Builds the runnable fat jar; `spring-boot:run`; the `build-info` goal writes the version file the meta endpoint reads. |
| `annotationProcessorPaths` | Tells `javac` to run Lombok. Listed explicitly because newer JDKs stop running processors that are merely found on the classpath. |
| Maven wrapper (`mvnw`) | Downloads the Maven version named in `.mvn/wrapper/maven-wrapper.properties`. Everyone, including CI, builds with the same Maven, and nobody has to install it. |

## 3. Decisions

| Decision | Why | Alternative |
|---|---|---|
| **Spring Boot 4.2.0**, Java 21 | Latest GA 4.x on start.spring.io on 2026-12-07. Java 21 is the installed LTS. | Boot 3.5: out of OSS support. |
| **Modular monolith, package by feature** | See [ADR 001](../adr/001-modular-monolith.md). | Microservices; package by layer. |
| **PostgreSQL 18, not 19** | 19.0 was only a few weeks old. 18 has had seven patch releases. Changing the major later is a one-line image change plus a dump/restore. | 19 (the "current major" the rules ask for). Flagged in PROGRESS.md for you to decide. |
| **Postgres on host port 5433** | This laptop already has a Postgres listening on 5432. | Stop the local Postgres. |
| **Compose ports bound to 127.0.0.1** | A dev database with a known password should not be reachable from the Wi-Fi network. | `"5433:5432"` binds to all interfaces. |
| **Docker Compose support only in `dev`** | `enabled: false` in the shared file, `true` in dev. Prod and CI must never start containers by themselves. | Leave it on everywhere and rely on the module being absent from the jar. |
| **`lifecycle-management: start-only`** | Containers keep running when the app stops, so restarts are fast and data stays. | `start-and-stop` (default): slower restarts. |
| **UTC everywhere** | See "The time zone bug" below. | Leave the JVM in the OS time zone. |
| **Deny-by-default security from the first commit** | No phase ever has an accidentally open endpoint. | Add security in Phase 2 only. |
| **Actuator: only `health` and `info` exposed; details hidden outside dev** | Actuator can show environment variables and heap dumps. | `include: "*"`. Never. |
| **Empty Liquibase changelog instead of switching Liquibase off** | The migration step runs from day one, and the test proves it. Phase 1 only adds an `include`. | `spring.liquibase.enabled=false` until Phase 1. |
| **A small UI in every phase** (changes the build plan) | You asked for a UI to test with. The plan had the dashboard only in Phase 14. Now `dashboard/` starts as a status page and gains a screen whenever a phase adds something visible. Phase 14 becomes "finish and polish". | Wait until Phase 14. |
| **Reference PDFs are not committed** | The GitHub repo is public. The guides stay on disk (`docs/reference/`, git-ignored). | Make the repo private, then commit them. |

### The time zone bug (worth remembering)

The first test run failed with:

```
FATAL: invalid value for parameter "TimeZone": "Asia/Calcutta"
```

The PostgreSQL JDBC driver sends the JVM's default time zone name when it opens a connection. Windows in India makes Java report the old name `Asia/Calcutta`. Current Postgres Docker images ship a time zone database without the old alias names, so the server refuses the connection. Nothing was wrong with our code or config.

Fix: the JVM runs in UTC. `PayForgeApplication.main()` sets it for the real app; a static block in `TestcontainersConfiguration` sets it for tests (tests do not call `main`). This is the right setting for a payments system anyway: a timestamp must mean the same thing on every machine.

## 4. Tests

| Test | What it proves |
|---|---|
| `PayForgeApplicationTests.contextLoads` | Every bean can be created and wired against real Postgres, Redis and Kafka. A bad property or a missing bean fails here. |
| `…healthIsUp` | `/actuator/health` is public and `UP`. Health includes the `db` and `redis` indicators, so the app really reached both. |
| `…healthHidesComponentDetailsOutsideDev` | Outside dev, anonymous callers see only the overall status. |
| `…liquibaseHasRun` | The `databasechangelog` table exists and has zero rows: Liquibase ran with an empty changelog. |
| `MetaControllerTests.metaIsPublicAndDescribesTheApp` | The endpoint is reachable without credentials and returns name, version, profile, time. |
| `…anythingNotOnTheAllowListNeedsAuthentication` | A path that does not exist returns **401**, not 404: anonymous users cannot map the API. |
| `…actuatorEndpointsThatAreNotAllowListedAreNotReachable` | `/actuator/env` is not reachable. |

Run them: `./mvnw verify`. Seven tests, about 25 seconds after the first run (the first run downloads the images).

## 5. Interview questions

**1. What does `@SpringBootApplication` do?**
It combines `@SpringBootConfiguration`, `@EnableAutoConfiguration` and `@ComponentScan`. Component scanning starts at the package of the annotated class, which is why the main class sits in the root package.

**2. How does auto-configuration decide what to configure?**
Each starter brings auto-configuration classes guarded by conditions: `@ConditionalOnClass` (is the library on the classpath?), `@ConditionalOnMissingBean` (did the developer already define this bean?), `@ConditionalOnProperty`. So adding the Redis starter gives a `RedisConnectionFactory`, and defining our own bean of that type makes Boot's version back off. We used exactly this: our `UserDetailsService` bean makes Boot skip its default in-memory user.

**3. Why `ddl-auto: validate` and a migration tool instead of `ddl-auto: update`?**
`update` guesses schema changes from entities. It never drops or renames, cannot migrate data, is not reviewable and behaves differently per environment. With Liquibase every change is a versioned file, reviewed in a pull request, applied once and in order everywhere. `validate` then fails startup if the code and the schema disagree, instead of failing later on a request.

**4. Why is `open-in-view` switched off?**
With it on, the persistence session and its database connection stay open for the whole HTTP request so lazy associations can load while the response is rendered. That hides N+1 queries and holds a pooled connection during slow work. In a payment flow that includes calls to the bank, so the pool runs dry under load. With it off, the service loads what it needs inside the transaction and returns a DTO.

**5. Why disable CSRF? Isn't that insecure?**
CSRF abuses credentials the browser sends automatically, which means cookies. This API authenticates with an `Authorization` header that JavaScript must attach on purpose, and another site's JavaScript cannot read our token. No automatic credential, no CSRF. If we ever put the token in a cookie, CSRF protection must come back.

**6. 401 or 403?**
401: the request has no valid credentials ("who are you?"). 403: the caller is known but not allowed. For another merchant's payment we will return 404, so we do not even confirm that the ID exists.

**7. Why Testcontainers and not H2?**
H2 is a different database. PayForge depends on Postgres features: `INSERT … ON CONFLICT DO NOTHING` for idempotency, `FOR UPDATE SKIP LOCKED` for the outbox, JSONB, real lock behaviour for the concurrency tests. Tests that pass on H2 would prove nothing about those. Testcontainers gives a real Postgres per test run; the cost is a few seconds and needing Docker.

**8. How do the tests know the database URL?**
They do not have one in any file. The container beans carry `@ServiceConnection`. Spring Boot reads host and mapped port from the started container and creates connection-details beans that take priority over `spring.datasource.*` properties. Ports are random, so parallel builds do not clash.

**9. How do you handle configuration and secrets across environments?**
One shared `application.yaml`, plus one file per profile for what differs. Secrets are never in the repo: `application-prod.yaml` contains only `${ENV_VAR}` placeholders without defaults, so a missing secret fails startup loudly. `.env.example` documents the variables; the real `.env` is git-ignored.

**10. What is graceful shutdown and why does a payment service need it?**
On SIGTERM the server stops accepting new requests and waits (30 s by default) for in-flight ones to finish before closing the context. Without it a deploy can cut a request between "bank charged the card" and "we stored the result".

## 6. Differences from the reference guides

| Reference (Boot 3.3) | Here (Boot 4.2) | Why |
|---|---|---|
| `spring-boot-starter-web` | `spring-boot-starter-webmvc` | Boot 4 split the starters into smaller modules. |
| `spring-boot-starter-test` | One `-test` starter per feature (`webmvc-test`, `data-jpa-test`, …) | Same modularisation. |
| `liquibase-core` dependency | `spring-boot-starter-liquibase` | In Boot 4 the auto-configuration lives in its own module; the bare library is no longer enough. |
| Jackson 2 (`com.fasterxml.jackson`) | Jackson 3 (`tools.jackson`) | Boot 4 default. Matters from Phase 1 when we write custom JSON code. |
| JUnit 5 | JUnit 6 | Boot 4.2 default; same annotations. |
| `docker-compose.yml`, `version: '3.8'` | `compose.yaml`, no `version` key | Current Compose file name; the `version` key is obsolete and ignored. |
| Postgres 16, Redis 7.2, Kafka 3.7 | Postgres 18, Redis 8.8, Kafka 4.4 | Current versions. Kafka 4 is KRaft-only (ZooKeeper support is gone). |
| Postgres volume at `/var/lib/postgresql/data` | Volume at `/var/lib/postgresql` | The Postgres 18 image moved its data directory. |
| Datasource URL and password written in `application-dev.yml` | No connection settings in dev; Boot's Docker Compose support supplies them | One source of truth (`compose.yaml`). |
| `spring.profiles.active: ${SPRING_PROFILES_ACTIVE:dev}` | `spring.profiles.default: dev` | Same effect, and it is the property made for "fallback when nothing is set". |
| JWT secret with a default value in `application.yml` | No secrets and no secret defaults in any file | A default secret is a secret that reaches production one day. Arrives in Phase 2 from env only. |
| Bind logging `org.hibernate.type.descriptor.sql: TRACE` | `org.hibernate.orm.jdbc.bind: TRACE` | Known issue 11: the old category prints nothing on Hibernate 6/7. |
| Actuator `show-details: always`, `metrics` exposed | Details only in dev; only `health` and `info` exposed | Do not leak internals. Metrics come in Phase 13 with protection. |
| Packages by layer (`domain`, `service`, `repository`, `web.rest`) | Packages by feature | Project rule; see ADR 001. |
| Dashboard in the final phase | A status page now, growing each phase | So each phase can be tried in a browser. |
