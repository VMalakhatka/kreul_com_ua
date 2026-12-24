# KREUL Java on the new VPS

This experimental profile lives on `codex/kreul-vps-full`. Production deployment scripts and WordPress are unchanged. Do not start a copy against the live database. Startup recovery can resume a queued full sync immediately, even when the website has no public traffic.

## Build from a reviewed Git revision

From the repository root, export only the tracked Maven project and the lab Dockerfile. The script refuses a different branch head or an existing output file.

```bash
revision=$(git rev-parse --verify refs/heads/codex/kreul-vps-full^{commit})
bash vps/context.sh "$revision" "/tmp/kreul-$revision.tar.gz"
```

Transfer the archive through the existing authenticated stage channel. Verify its SHA-256 on both systems. On the isolated build machine, set `revision` to the same full commit hash and run the following command using its Docker operator account.

```bash
docker build --platform linux/amd64 --build-arg REVISION="$revision" \
  --tag "kreul-vps-full:git-$revision" - < "kreul-$revision.tar.gz"
```

This separate build uses Maven 3.9.9 on Java 17 and runs `mvn verify`. It needs the external Maven and container repositories on a cold build. Git, Maven and the Git remote credentials are not required on the VPS. The normal project Dockerfile used by the legacy deploy script skips tests. The lab build has no deploy, public port, database or restart step. The parent tags can change. Record the resolved image ID, base digests, commit, test output and final archive hash before promotion. Promote a single tested image without rebuilding. Keep the prior image, its configuration and a database rollback plan available. A Git revision alone does not capture mutable base images, external services or database state.

## Offline rehearsal route

`vps/package.py BASE_ARCHIVE MAVEN_JAR OUTPUT_DIR` uses Python 3.11+ and the pinned, sanitized Dec 22 rehearsal Docker archive. It checks the source digest, config and seven runtime layers and creates a new application layer with the verified JAR. The final image uses an unprivileged user. The archive is a different artifact from the optional Maven Docker build above. Verify its own import and cold start before promotion.

The lab runs the new JAR read-only over the verified base runtime. The production scripts inject a small heap, serial GC, compiler and processor limits and a reduced thread stack. The experiment selects G1, 128–768 MiB heap and no JVM processor count, compiler count or stack override. Docker lab limits are 4 CPUs, 1536 MiB, 256 PIDs. Keep one application instance, the SQL connection pool limit, one active full-sync slot and the per-job guards. The product snapshot worker now releases its busy flag and restores the previous state if the source lookup or executor submission fails. Protected launch credentials are supplied at runtime. There is no fallback to embedded production logins. Do not make any administrative Java endpoint public.

## Isolated acceptance checks

- The Spring context test has fake connections, no migration, a mock job store and three independent executors. The latch proves concurrent execution of synthetic tasks only.
- On a **dedicated disposable** stage machine, use the matching local launcher with `vps/lab.py`. It checks the JAR digest and creates a temporary MariaDB with an empty wp_posts table and a Unix socket. It runs two application starts on the same schema with fake endpoints and checks G1, V1–V20, no resumed jobs and health requests. Docker uses no networking or published ports and a read-only root. The alternate Linux check uses a private network namespace with loopback only. These checks do not exercise live business flows.
- `vps/fixtures.py pack REPOSITORY OUTPUT_ZIP` takes the nine opt-in database suites from Maven test output and the matching JUnit libraries. Run only with the launcher inside an isolated mapped user and network namespace. The fixture server uses port 13370 on **its own loopback**, never the host database. Use separate disposable schemas `availability_test` and `reservation_test`. The latter checks partially applied DDL. Validate V18 before applying exactly V19 and V20, verify earlier checksums, then validate V20 and verify an idempotent restart. MySQL-only tests are outside the MariaDB run. Never use a real database as the fixture.
- Before any cutover, restore a recent full offline copy. Block external writes, mail, payment callbacks, shipping labels, fiscal actions and queued jobs until reconciled. Compare catalogue, orders, stock, price, reports and media. Check the actual scheduler and permissions, authentication, backup restore, traffic switch and rollback. Measure SQL locks, queue times, request latency and container memory under realistic concurrency. The HTTP liveness response is not a functional readiness check.

## Evidence from the 24 December rehearsal

The offline build on the Mac passed 702 tests with 41 skipped. The new JAR (SHA-256 prefix 2362a22ca7de) ran twice in a Linux namespace and twice as a read-only mount in Docker on the new VPS. The two Docker starts took 7.7 seconds each. Both saw all 20 migrations, zero sync jobs and eight successful health responses. The separate database run recompiled the two adjusted tests and passed 37 MariaDB cases. Seven MySQL-only cases were inapplicable. The temporary databases were removed. The Git-based Docker build and production traffic switch were not part of those tests.
