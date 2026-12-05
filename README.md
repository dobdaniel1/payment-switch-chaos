# payment-switch-chaos

[![chaos](https://github.com/dobdaniel1/payment-switch-chaos/actions/workflows/ci.yml/badge.svg)](https://github.com/dobdaniel1/payment-switch-chaos/actions/workflows/ci.yml)
![testcontainers](https://img.shields.io/badge/Testcontainers-2.0-2c7fb8)
![toxiproxy](https://img.shields.io/badge/Toxiproxy-2.12-6f42c1)
![java](https://img.shields.io/badge/java-17%2B-orange)

Chaos and resilience tests for a card payment switch, in Java with Testcontainers and Toxiproxy.

The system under test is [payment-switch-simulator](https://github.com/dobdaniel1/payment-switch-simulator). The tests break the network between a terminal and the switch, and between the switch and its PostgreSQL database, then check that the switch stays correct: no transaction charged twice, none half recorded, every terminal answered in time, and a recovery without restarts.

## How it is wired

The tests start everything themselves on a private Docker network. The switch is built from its own Dockerfile.

```
test ──▶ Toxiproxy ──▶ switch ──▶ Toxiproxy ──▶ PostgreSQL
         (terminal line)          (database line)
test ─────────────────▶ switch                    direct, never faulted: used to check what the switch holds
test ─────────────────────────────────────────▶ PostgreSQL   direct: sees a row only once its commit is done
```

Every test starts with both lines healthy and the switch's data reset.

## Scenarios

| Scenario | Fault | Must hold |
|---|---|---|
| Lost response | The switch's answer to a purchase or reversal never reaches the terminal, which retries | One transaction; the retry returns the original with `duplicate: true` |
| Retry storm | 10 identical purchases in flight together, database replies delayed 200 ms | 1 created, 9 duplicates, same id, one transaction |
| Slow database | Every database reply delayed 100 ms | Purchase, reversal and settlement totals correct; 30 concurrent purchases all complete |
| Lost commit acknowledgement | The database commits, then the connection dies before the switch hears | Retry or reversal by STAN finds the committed purchase; no second charge |
| Random cuts | Database connections cut while 30 purchases are in flight | Each purchase recorded exactly once after retries; the switch carries on without a restart |
| Database outage | Database unreachable, then back | Fails fast, readiness reports it, recovers by itself |
| Database stall | Database accepts connections but never answers | The switch answers within 5 s and its health check stays responsive |
| Terminal reversal | The terminal reverses by terminal and STAN after an unclear outcome, while the purchase is still running, or before the purchase even arrives | The purchase ends reversed, once, and settles nothing |

## What it found

The first run against the switch (commit `48133b4`) passed 9 of 12 tests. The 3 failures were real defects:

1. **Readiness lied.** The only health endpoint answered `200 ok` while the database was unreachable, so Docker and load balancers would keep sending terminals to a switch that could not authorize.
2. **A stalled database hung the switch.** With the database accepting connections but never answering, a purchase got no answer at all within 20 s. Nothing between the request and the database had a timeout.
3. **The stall took the health check down too.** With 60 purchases stuck, `/health` stopped answering: it ran on the same request threads, all blocked.

They also showed a design gap. After an unclear outcome (a 500 sent after the money had already moved) a terminal's only safe move was to retry: the reversal API needed the switch's transaction id, which the terminal never received.

The switch now:

- separates `/health` (liveness) from `/ready` (the database answers within a second), both off the request threads;
- answers 503 at a 4 s deadline while the stuck work finishes in the background, with connect, pool and statement timeouts on the database;
- accepts a reversal by terminal and STAN, as an ISO 8583 0400 does. If the purchase has not arrived yet, the reversal is recorded and the purchase is reversed as soon as it is approved. An advisory lock per transaction, shared by purchases and exclusive for reversals, makes a purchase and its reversal take turns so neither can miss the other.

All 15 tests now pass, three full runs in a row. A load test before and after the change (3 minutes at 50 transactions per second against PostgreSQL) shows no errors either way and the purchase median moving from 6 to 7 ms, the cost of the two extra database round trips.

## Two techniques worth knowing

**Losing exactly the commit acknowledgement.** Timing a cut to land between "the database committed" and "the switch heard" is unreliable. Instead the test holds every database reply for 300 ms, sends one purchase, and polls PostgreSQL directly until the row is visible. A row is visible to another session only after its commit completes, so at that moment the acknowledgement is guaranteed to be sitting in the proxy. The test then disables the database line. It reproduces the case every time.

**`reset_peer` does not drop data already delayed.** Toxiproxy's `reset_peer` toxic lets through bytes already held by a `latency` toxic, so a commit acknowledgement survived it. Disabling the proxy closes every connection and drops what it holds. A cut in the upstream direction also only fires when the switch sends something, so it never hits a connection that is just waiting for a reply.

## Run locally

Needs Docker and Java 17 or later. The switch is built from a checkout next to this one:

```bash
git clone https://github.com/dobdaniel1/payment-switch-simulator
git clone https://github.com/dobdaniel1/payment-switch-chaos
cd payment-switch-chaos && mvn test
mvn test -Dswitch.dir=/path/to/payment-switch-simulator   # a checkout somewhere else
```

The first run builds the switch image and pulls PostgreSQL and Toxiproxy; later runs take under a minute.

## Project layout

```
src/test/java/io/github/dobdaniel1/chaos/
  ChaosTest              containers, proxies, data reset and helpers shared by every test
  SwitchClient           HTTP client that reports timeouts and cut connections as outcomes
  LostResponseTest       terminal line faults
  RetryStormTest
  SlowDatabaseTest       database line faults
  ConnectionResetTest
  DatabaseOutageTest
  DatabaseStallTest      restarts the switch after each test: stuck requests never finish
  TerminalReversalTest   reversal by terminal and STAN under faults
```

## CI

Every push and every night: GitHub Actions checks out the switch, and Testcontainers builds it and starts PostgreSQL and Toxiproxy on the runner. Test reports are uploaded as an artifact.

## License

MIT
