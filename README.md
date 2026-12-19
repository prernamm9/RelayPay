# RelayPay

RelayPay is a Java and Spring Boot project that simulates wallet payments when the internet connection is unreliable.

I wanted to see what happens when someone sends a payment, loses connection and tries again. The browser saves a signed payment request locally. Once the connection is back, the server checks the request and updates both wallets. Retrying the same successful payment won’t debit the sender twice.

**Offline payments stay pending until the server accepts them.** The app uses simulated INR and runs locally.

## How it works

1. The browser creates two demo wallets with ₹10,000 each.
2. When you send money, the browser signs the request and saves it in IndexedDB.
3. Once online, the app sends the request to the server. The server checks the signature, payment ID, expiry and available balance.
4. The debit, credit and balance updates are saved together in one database transaction.

A refund creates a separate transaction linked to the original payment. You can also check whether each wallet balance matches its ledger entries.

## Tech stack

- Java 21, Spring Boot, Maven and Spring JDBC
- HTML, CSS, JavaScript, Web Crypto API, IndexedDB and a service worker
- H2 for local development and PostgreSQL with Docker Compose
- Kafka and Redis for payment events, Prometheus and Grafana for monitoring

## Run locally

With JDK 21 and Maven 3.9 installed, run these commands from a terminal.

```sh
git clone https://github.com/prernamm9/RelayPay.git
cd RelayPay
mvn spring-boot:run
```

Open [localhost:8080](http://localhost:8080) in Chrome or Edge. This starts the app with H2. Docker is optional.

## Try an offline payment

Select **Go offline**, send ₹250 to Kite Books and check the device queue. The sender’s settled balance should still be ₹10,000.

Select **Go online**. Once the payment settles, the sender should have ₹9,750 and Kite Books should have ₹10,250. Switch to Kite Books, select **Refund** and run **Check ledger**.

To test a real disconnect, let the first sync finish, then select **Offline** in the browser’s Network panel. Queue a payment and reload the page before reconnecting. The request should still be there.

## Tests

Run `mvn test` to check duplicate payments, refunds, expired or modified requests, concurrent transfers, rollback and reconciliation.

One [test](src/test/java/pay/LedgerTest.java) submits 24 transfers of ₹1,000 from a wallet holding ₹10,000. It checks that exactly 10 succeed and that the sender’s balance ends at zero.

<details>
<summary>PostgreSQL and browser tests</summary>

For PostgreSQL use a **dedicated disposable test database** owned by relay and set TEST_DB to its JDBC URL and SPRING_DATASOURCE_PASSWORD to its password. Run `mvn test` again. The tests insert fixtures and temporarily impose a failure constraint. Never point them at a shared database. See .github/workflows/check.yml.

For a browser test, start the server, install Python Playwright with `python -m pip install playwright`, run `python -m playwright install chromium` and then `python tests/browser.py`. Use a disposable local instance.

</details>

## Docker setup

Stop the local server first. From the project root, run `docker compose up --build`. Use a separate browser profile for this independent database. Docker downloads images on first run. Services bind to loopback.

| Component | Where to look |
| --- | --- |
| UI and Spring Boot | http://localhost:8080 |
| JSON audit | http://localhost:8080/api/audit |
| Metrics | http://localhost:8080/actuator/prometheus |
| Prometheus | http://localhost:9090/targets |
| Grafana | http://localhost:3000/d/relaypay (admin / local_demo_only) |

Choose the RelayPay dashboard in Grafana. Observe transfer count, unpublished events, audit errors and HTTP traffic. The UI polls every five seconds. Reconciliation runs every 15 seconds and on demand. Inspect the Redis projection with `docker compose exec redis redis-cli ZREVRANGE relay:activity 0 9 WITHSCORES`.

**Failure drill** — After the stack is healthy run `docker compose stop kafka`, settle a transfer and observe the outbox backlog. Restart with `docker compose start kafka`. Watch the backlog drain as delivery retries. Use `docker compose down` to stop and retain the database. The standalone H2 mode leaves outbox records pending by design.

## API

| Endpoint | Request |
| --- | --- |
| POST /api/wallets | JSON id (UUID) and key (base64 SPKI P-256 public key) |
| POST /api/payments | JSON id, payer, recipient, amount, created, original and signature |
| GET /api/wallets/{id} | X-Time in Unix milliseconds and X-Proof over `read-v1|id|time` within 60 seconds |
| GET /api/audit | Global counts drift and broken |

Sign the UTF-8 string `relay-v1|id|payer|recipient|amount|created|original` with ECDSA SHA-256. Use lowercase UUIDs, integer paise, Unix milliseconds and an empty final field for ordinary transfers. Send original as JSON null in that case. Signature encoding is base64 of raw P1363 bytes. A new payment can be up to 24 hours old or 60 seconds ahead. The demo caps individual payments at ₹10 lakh.

## Design notes

[Ledger.java](src/main/java/pay/Ledger.java) locks the two wallets in a consistent order before checking available funds. Amounts are stored in paise to avoid rounding errors.

The database also records an event in the same transaction. In Docker mode, [Events.java](src/main/java/pay/Events.java) publishes these events to Kafka and retries failed deliveries. Redis indexes activity by payment ID, so receiving an event twice updates the same entry. The database remains the source of truth for balances.

## Limitations

- Keep the demo on localhost. Both wallets are accessible from the same browser profile. Anyone with access to that profile can sign requests.
- Pending requests expire after 24 hours. Funds aren’t reserved offline, so a payment can fail if another one settles first. An unexpired request rejected for insufficient funds can be submitted again.
- Sync runs while the app is open. Clearing browser data removes the keys and pending payments. There’s no account recovery.
