package org.example.proect.lavka;

import org.junit.jupiter.api.Test;
import org.example.proect.lavka.dao.wp.FullSyncJobStore;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.task.TaskExecutor;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
        "spring.flyway.enabled=false",
        "wp.ping.enabled=false",
        "lavka.folio.balance-snapshot.scheduled-enabled=false",
        "lavka.folio.balance-snapshot.recovery-enabled=false",
        "MSSQL_URL=jdbc:jtds:sqlserver://127.0.0.1:1;databaseName=Offline",
        "WP_DB_URL=jdbc:mariadb://127.0.0.1:1/offline",
        "MSSQL_USER=fixture", "MSSQL_PASS=fixture", "WP_DB_USER=fixture", "WP_DB_PASS=fixture",
        "API_BASE_URL=http://127.0.0.1:1", "API_USER=fixture", "API_PASS=fixture",
        "WOO_BASE_URL=http://127.0.0.1:1", "WOO_LAVKA_URL=http://127.0.0.1:1",
        "WOO_KEY=fixture", "WOO_SECRET=fixture", "OVH_ACCESS_KEY=fixture", "OVH_SECRET_KEY=fixture"
})
class ProectLavkaApplicationTests {

    // With Flyway off there is no job table. Recovery must never resume real work in a context test.
    @MockBean FullSyncJobStore jobStore;
    @Autowired ApplicationContext context;

    @Test
    void independentExecutorsOverlapWithoutIssuingDatabaseCommands() throws InterruptedException {
        var started = new CountDownLatch(3);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(3);
        try {
            for (String name : List.of("folioBalanceSnapshotExecutor", "folioProductSnapshotExecutor",
                    "folioAccountingPriceExecutor")) {
                context.getBean(name, TaskExecutor.class).execute(() -> {
                    started.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                });
            }
            assertTrue(started.await(10, TimeUnit.SECONDS), "Independent executors did not overlap");
        } finally {
            release.countDown();
        }
        assertTrue(finished.await(5, TimeUnit.SECONDS));
    }

    @Test
    void contextLoads() {
    }

}
