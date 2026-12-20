---
name: test-generation
description: Generate meaningful JUnit 5 tests for this repository, including unit tests with Mockito, integration tests with Testcontainers PostgreSQL/Redis and WireMock, and concurrency tests. Use when adding behavior or when asked to improve test coverage of a specific scenario.
---

# Test generation

## Instructions
1. Identify the **behavior** to test, not the method. Write the test name as the expected behavior:
   `holdSeats_whenAnySeatTaken_rollsBackAllSeats`.
2. Choose the level:
   - **Unit** (`*Test.java`): pure logic such as state machine tables, error classification, retry predicates,
     backoff math. Mock only collaborators across a boundary.
   - **Integration** (`*IT.java`): anything involving SQL, transactions, locking, Redis or HTTP. Use the
     module's integration-test base class where one exists (`AbstractReservationIT`, `AbstractProviderIT`;
     Testcontainers + `@DynamicPropertySource`) and WireMock for the payment
     provider. **Never mock the database for locking tests.**
   - **Concurrency**: `ExecutorService` + a start `CountDownLatch` so all threads release together. Assert
     invariants from the database (count of BOOKED seats, distinct owners), not just return values.
3. Arrange time with the injected test `Clock`, never with `Thread.sleep`, except when waiting for real async
   work (use Awaitility).
4. Each failure-scenario test must prove that it **would fail** without the guarding code. Say how in a comment.
5. Run it: `./mvnw -pl :<module> -am verify -Dit.test=<ClassName>`. Report the real result.

## Review criteria
- Deterministic: no reliance on scheduling order except under explicit latches.
- Asserts both the response and the persisted state.
- No sleeping-based flakiness. Use Awaitility with a timeout.

## Expected output
The test file(s), the exact command run, and its actual output summary (passed/failed counts).
