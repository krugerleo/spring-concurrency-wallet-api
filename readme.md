# Financial Transaction API — Concurrency & Idempotency

A small Spring Boot project I built to understand two things that are easy to get wrong in a wallet API:

- what happens when two transfers hit the same wallet at the same time;
- what happens when a client retries a request it never got an answer for.

The first part is about database locking. The second is about idempotency. Most of this README is about the second, because that's where I found a real bug.

## The problem

A client sends a transfer with an idempotency key. The server processes it, but the response is lost — timeout, network, pod restart. The client retries, which is the correct thing to do. Without protection, the money moves twice.

The usual answer is a unique key in the database. I had that. My first version still failed under concurrency.

## What I had

`TransactionService.transfer` did:

1. look up the key;
2. if it exists, return the stored transaction;
3. otherwise, lock both wallets, move the money and save the transaction.

Sequentially it works. Under load it doesn't.

## The bug

I wrote a test with 100 threads sending the same key at the same time. Two `CountDownLatch`es make them start together — one latch says "I'm ready", the other is the starting gun.

Before the fix:

```text
Successes: 91
Failures:  9   (DataIntegrityViolationException: unique idempotency_key)
```

The unique index prevented a second row, so the money moved once. But 9 clients got an error instead of the response. The data was right; the API contract was wrong.

Why 9 and not 99? Hikari has 10 connections by default, so only about 10 threads run at a time. One wins. The other 9 passed the lookup before the first commit and then hit the unique index. The other 90 got a connection later, found the row and replayed.

## The fix

The transaction that hits the unique violation has to roll back before I can query again. So I split the work:

- `TransactionWriter` does the transfer inside its own `@Transactional`;
- `TransactionService` coordinates: fast lookup, call the writer, and on a duplicate query again in a new transaction and replay.

Two Spring details that matter here:

- catching the exception inside the same transaction doesn't work — the transaction is already marked rollback-only;
- `@Transactional` on a method called from the same bean is ignored (self-invocation). That's why the writer is a separate bean.

After:

```text
Successes: 100
Failures:  0
```

## Same key, different payload

An idempotency key without a payload check is only half the story. If a client reuses the key with another amount, the old code would return the previous transaction:

```text
key ABC, 10.00  -> stored
key ABC, 500.00 -> returns the 10.00 transaction as if it were a success
```

That's worse than an error. So the transaction now stores a `requestHash` — SHA-256 of source wallet, destination wallet and amount — and the replay compares it:

- same hash → replay;
- different hash → `409 Conflict`.

The amount is normalized before hashing, so `10.0` and `10.00` produce the same hash.

## How concurrency is actually resolved

Not in Java. The database decides.

```text
request
  |
  v
findByIdempotencyKey
  | found  -> compare hash -> replay / 409
  | missing
  v
TransactionWriter (own transaction)
  | unique violation
  v
re-query -> compare hash -> replay / 409
```

With N requests using the same key:

1. all of them can pass the initial lookup;
2. each tries to insert the key in its own transaction;
3. the unique index lets one commit;
4. the others get a duplicate error and roll back — including the debit and credit, because they're in the same transaction;
5. each loser queries again, compares the hash and replays (or returns 409).

The pessimistic lock (`SELECT ... FOR UPDATE`) protects the balance from lost updates. The unique key protects idempotency. They are different protections.

## Before / after

| Scenario | Before | After |
|---|---|---|
| 100 concurrent requests, same key | 1 effect, 9 errors | 1 effect, 100 responses |
| Same key, same payload | replay | replay |
| Same key, different payload | wrong replay | 409 |
| Different keys, concurrent | correct | correct |

## What's tested

- `TransactionConcurrentIdempotencyTest`: 100 threads, same key, same payload. Asserts one transaction, 100 identical responses and the final balance.
- `TransactionIdempotencyConflictTest`: same key with different payload (409), same payload (replay), `10.0` vs `10.00` (same hash).
- `TransactionServiceConcurrencyTest`: different keys at the same time; the lock keeps the balance correct.
- `TransactionIdempotencyTest`: the simple sequential case.

```bash
mvn test
```

To run the app:

```bash
mvn spring-boot:run
```

H2 console: `http://localhost:8080/h2-console` (JDBC URL `jdbc:h2:mem:walletdb`, user `sa`, empty password).

## Trade-offs and what this is not

This is the short version of idempotency: try the write and handle the conflict. It has a cost. The losing requests still do the work — they lock the wallets, debit, credit and only then hit the unique index. With a local database that's cheap. With a slow external provider it isn't.

The fuller version, which I'd use for a payment provider, reserves the key first with a status (`IN_PROGRESS` / `COMPLETED`), stores the response and handles a key stuck in progress after a crash. It also needs TTL and cleanup. I left that out on purpose: this project is about the core mechanism.

Other things I considered:

- **Redis with TTL**: fast and self-cleaning, but it's a second write. If Redis loses the key, you duplicate; if the database write fails after the Redis set, you block a retry that never happened. The database stays the source of truth; Redis would be an optimization.
- **The key as a hash of the payload**: simpler, no separate hash column, but it turns idempotency into content deduplication. Two intentional identical payments within the window become one. The key has to identify the attempt, not the content.
- **No key at all**: doesn't work for a delta. The server can't tell a retry from a new intentional transfer. Without an identity from the client, the best you can do is deduplicate by content, with the same problem.

## The contract with the client

The server only guarantees "at most one effect per key". If the client generates a new key on every click, the server sees two different intents and processes both. The key has to be generated once per user action and reused on retries — not per HTTP call.

That's a real limitation, not a bug, and it's worth being explicit about.

## Architecture

```text
src/main/java/com/walletapi/
├── transaction/   # entity, DTO, controller, service, writer, hasher
├── wallet/        # wallet entity and pessimistic locking repository
└── ...
```

The idempotency key currently comes as a field in the request body. A header (`Idempotency-Key`) would be the usual convention; I kept the body field to keep the DTO simple.

## Stack

- Java 21, Spring Boot
- Spring Data JPA / Hibernate
- H2 (in-memory) for the tests
- JUnit 5

## What's next (and why it's not here)

This POC stops at the core mechanism. The rest belongs to the next iteration, not to this repository:

- **PostgreSQL + Testcontainers** — H2 hides some lock and isolation behavior; the real database test is the next step.
- **Full idempotency table (`IN_PROGRESS` / `COMPLETED`, TTL, crash recovery)** — needed when there's a slow external provider and a stored response. Here the operation is local and fast, so the unique key + replay is enough to show the idea.
- **Key derivation at the edge** — only worth it if this becomes a gateway concern.
