# RelayPay • offline payment simulation

A browser wallet and Spring Boot settlement service. Practise sending simulated INR while disconnected, then inspect the database decisions that occur on reconnect. No bank integration or real money. All services run locally.

## Start on Windows

1. Install Java 21 and verify with `java -version`. Extract the entire release ZIP to a writable folder.
2. Double-click **run-windows.bat** or run `java -jar relaypay.jar` from the extracted folder.
3. Wait for "Started RelayPay" and open **http://localhost:8080** in Chrome or Edge. The first visit requires the local server. No internet connection is needed with the bundled JAR.
4. Leave the terminal open. Press Ctrl+C to stop. Launch from the same directory next time so the H2 database in data/ is reused.

For a source checkout, use JDK 21 and Maven 3.9. Run `mvn clean package` then `java -jar target/relaypay-1.0.jar`. The first build downloads dependencies. The built JAR is excluded from Git. Use a fresh browser profile when switching between databases.

## Five-minute walkthrough

1. The browser creates two independent signing keys and registers two simulated wallets. Each receives ₹10,000 from the demo reserve. Copy wallet IDs if sending between browser profiles on the same server.
2. In Prerna's wallet choose **Go offline**. This pauses new sync attempts in this tab. Enter 123.45 for Kite Books. Click **Sign & queue**. Check that the settled balance is still ₹10,000.
3. Choose **Go online**. The new settled balance should be ₹9,876.55. Switch to Kite Books and verify ₹10,123.45.
4. Choose **Refund** on the incoming payment, confirm it and check both balances. Use **Check ledger** to run reconciliation.
5. For a real disconnect, wait for the first successful sync, then select Offline under DevTools → Network. Queue a transfer and reload normally with the network still offline. Restore networking and click **Sync now**. The simulation button alone resets on reload.
6. Try two ₹7,000 debits offline from a fresh ₹10,000 wallet. Only one can settle. Review the rejection under Device queue. A queued instruction never constitutes proof of receipt.

## Full stack

Stop the local JAR first. With Docker Compose v2 run `docker compose up --build`. Use a separate browser profile for this independent database. Docker downloads images on first run. Services bind to loopback.

| Component | Where to look |
| --- | --- |
| UI and Spring Boot | http://localhost:8080 |
| JSON audit | http://localhost:8080/api/audit |
| Metrics | http://localhost:8080/actuator/prometheus |
| Prometheus | http://localhost:9090/targets |
| Grafana | http://localhost:3000/d/relaypay (admin / local_demo_only) |

Choose the RelayPay dashboard in Grafana. Observe transfer count, unpublished events, audit errors and HTTP traffic. The UI polls every five seconds. Reconciliation runs every 15 seconds and on demand. Inspect the Redis projection with `docker compose exec redis redis-cli ZREVRANGE relay:activity 0 9 WITHSCORES`.

**Failure drill** — After the stack is healthy run `docker compose stop kafka`, settle a transfer and observe the outbox backlog. Restart with `docker compose start kafka`. Watch the backlog drain as delivery retries. Use `docker compose down` to stop and retain the database. The standalone H2 mode leaves outbox records pending by design.

## Design and trade-offs

- **Device** — app.js generates non-exportable Web Crypto ECDSA private keys in IndexedDB. The service worker caches only the UI. The browser stores signed orders before sending and refreshes both snapshots while the page is open. Close the tab and delivery resumes on the next visit. The queue is local to the browser and origin. Cached balances are historical.
- **Settlement** — Ledger.java verifies the signature, locks wallet rows by ascending UUID string, checks for prior success, validates age and available funds, then writes the payment, two opposite postings, two balances and the outbox row in one transaction. Amounts are integer paise. A duplicate successful ID with identical fields returns the prior success. A conflicting ID fails. Permanent client rejections are displayed locally. Failed orders are not stored as server-side tombstones, so a retained valid instruction rejected for low funds could be resubmitted before expiry.
- **Refund** — the original recipient signs a new full reversal. The server checks the parties, amount, balance and unique original reference. The original record is retained. No partial refunds.
- **Distribution** — one authoritative SQL ledger keeps settlement atomic. Events.java leases committed outbox rows and publishes IDs to Kafka with capped exponential backoff. A crash after publication can repeat an event. Redis uses the payment ID as a sorted-set member so a repeat updates the same item. Redis is disposable and never authorizes transfers. Its index may lag or require a rebuild from SQL after loss. The Kafka broker and SQL database are single instances.
- **Reconciliation** — the audit compares each balance to its posting sum and checks both postings against each payment. It reports inconsistencies without rewriting history. This is an internal check, without external bank statements.

## API contract

| Endpoint | Request |
| --- | --- |
| POST /api/wallets | JSON id (UUID) and key (base64 SPKI P-256 public key) |
| POST /api/payments | JSON id, payer, recipient, amount, created, original and signature |
| GET /api/wallets/{id} | X-Time in Unix milliseconds and X-Proof over `read-v1|id|time` within 60 seconds |
| GET /api/audit | Global counts drift and broken |

Sign the UTF-8 string `relay-v1|id|payer|recipient|amount|created|original` with ECDSA SHA-256. Use lowercase UUIDs, integer paise, Unix milliseconds and an empty final field for ordinary transfers. Send original as JSON null in that case. Signature encoding is base64 of raw P1363 bytes. A new payment can be up to 24 hours old or 60 seconds ahead. The demo caps individual payments at ₹10 lakh.

## Tests

Run `mvn test` for H2. For PostgreSQL use a **dedicated disposable test database** owned by relay and set TEST_DB to its JDBC URL and SPRING_DATASOURCE_PASSWORD to its password. Run `mvn test` again. The tests insert fixtures and temporarily impose a failure constraint. Never point them at a shared database. See .github/workflows/check.yml.

For a browser test, start the server, install Python Playwright with `python -m pip install playwright`, run `python -m playwright install chromium` and then `python tests/browser.py`. Use a disposable local instance.

## Boundaries

Keep this demo on localhost. It has open demo funding, shared browser access to both wallets, no human authentication or device recovery, no production secret management, and no trusted offline hardware. Anyone controlling the profile or executing same-origin scripts could request signatures. Local data is not separately encrypted. Clearing browser data loses keys and pending orders. Network delivery can be delayed and concurrent orders can spend the available balance first. Do not release goods based on a pending order. A real deployment would require identity controls, key lifecycle management, transport protection, fraud controls, independent security review and operational safeguards.
