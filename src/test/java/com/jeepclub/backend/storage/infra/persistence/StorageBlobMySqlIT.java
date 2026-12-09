package com.jeepclub.backend.storage.infra.persistence;

import com.jeepclub.backend.storage.core.repository.BlobCatalog;
import com.jeepclub.backend.storage.infra.persistence.adapter.BlobCatalogAdapter;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@TestPropertySource(properties = "spring.jpa.properties.hibernate.session_factory.statement_inspector="
        + "com.jeepclub.backend.storage.infra.persistence.StorageBlobMySqlIT$FirstInsertBarrier")
class StorageBlobMySqlIT extends StorageUploadFlowTest {
    public static class FirstInsertBarrier implements StatementInspector {
        private static final ThreadLocal<CyclicBarrier> ACTIVE = new ThreadLocal<>();

        @Override
        public String inspect(String sql) {
            var barrier = ACTIVE.get();
            if (barrier != null && sql.startsWith("insert into storage_blobs ")) {
                try {
                    barrier.await(4, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted before competing blob insert", interrupted);
                } catch (java.util.concurrent.BrokenBarrierException | java.util.concurrent.TimeoutException failure) {
                    throw new IllegalStateException("Both catalog transactions must reach their first insert", failure);
                }
            }
            return sql;
        }
    }

    @org.junit.jupiter.api.Test
    void firstReservationRaceRecoversTheWinningBlobThroughTheCatalog() throws Exception {
        byte[] bytes = image(224);
        String digest = BlobCatalogAdapter.digest(bytes);
        assertThat(jdbc.queryForObject(
                "select count(*) from storage_blobs where sha256=?", Long.class, digest)).isZero();
        var bothReachedInsert = new java.util.concurrent.atomic.AtomicBoolean();
        var barrier = new CyclicBarrier(2, () -> bothReachedInsert.set(true));
        var executor = Executors.newFixedThreadPool(2);
        java.util.concurrent.Callable<BlobCatalog.Blob> store = () -> {
            FirstInsertBarrier.ACTIVE.set(barrier);
            try {
                return blobs.store(bytes);
            } finally {
                FirstInsertBarrier.ACTIVE.remove();
            }
        };
        try {
            var first = executor.submit(store);
            var second = executor.submit(store);
            var winner = first.get(20, TimeUnit.SECONDS);
            assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(winner);
            assertThat(bothReachedInsert).as("Both transactions attempted the first insert").isTrue();
            assertThat(winner.sha256()).isEqualTo(digest);
            assertThat(jdbc.queryForObject(
                    "select count(*) from storage_blobs where sha256=? and ready=true", Long.class, digest)).isEqualTo(1);
            assertThat(blobs.read(winner)).containsExactly(bytes);
        } finally {
            executor.shutdownNow();
        }
    }

    @org.junit.jupiter.api.Test void duplicateReservationLeavesOneDigestThatStoreCanComplete() throws Exception {
        byte[] bytes=image(223);
        String digest=com.jeepclub.backend.storage.infra.persistence.adapter.BlobCatalogAdapter.digest(bytes);
        String reserveSql="insert into storage_blobs(sha256,size_bytes,created_at,ready) values(?,?,current_timestamp(6),false)";
        org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject(
                "select count(*) from storage_blobs where sha256=?",Long.class,digest)).isZero();

        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        var competitorConnected=new java.util.concurrent.CountDownLatch(1);
        try (var reserver=java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword())) {
            reserver.setAutoCommit(false);
            try(var insert=reserver.prepareStatement(reserveSql)) {
                insert.setString(1,digest);
                insert.setLong(2,bytes.length);
                org.assertj.core.api.Assertions.assertThat(insert.executeUpdate()).isEqualTo(1);
            }

            var pending=executor.submit(() -> {
                try (var competitor=java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());
                     var insert=competitor.prepareStatement(reserveSql)) {
                    insert.setString(1,digest);
                    insert.setLong(2,bytes.length);
                    competitorConnected.countDown();
                    return insert.executeUpdate();
                }
            });
            org.assertj.core.api.Assertions.assertThat(competitorConnected.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    .as("The second connection prepares the competing insert before the reservation commits")
                    .isTrue();
            reserver.commit();
            var conflict=org.junit.jupiter.api.Assertions.assertThrows(
                    java.util.concurrent.ExecutionException.class,
                    () -> pending.get(20,java.util.concurrent.TimeUnit.SECONDS));
            org.assertj.core.api.Assertions.assertThat(conflict.getCause())
                    .isInstanceOfSatisfying(java.sql.SQLIntegrityConstraintViolationException.class,
                            error -> org.assertj.core.api.Assertions.assertThat(error.getErrorCode()).isEqualTo(1062));

            var stored=blobs.store(bytes);
            org.assertj.core.api.Assertions.assertThat(stored.sha256()).isEqualTo(digest);
            org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject(
                    "select count(*) from storage_blobs where sha256=? and ready=true",Long.class,digest)).isEqualTo(1);
            org.assertj.core.api.Assertions.assertThat(blobs.read(stored)).containsExactly(bytes);
        } finally {
            executor.shutdownNow();
        }
    }

    @org.junit.jupiter.api.Test void scopedJdbcNetworkTimeoutEndsARealBlockedReadAndPoolRemainsUsable() throws Exception {
        String lock = "back628-network-read";
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var blocker = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             var statement = blocker.prepareStatement("select get_lock(?,0)")) {
            statement.setString(1, lock);
            try (var row = statement.executeQuery()) {
                org.assertj.core.api.Assertions.assertThat(row.next() && row.getInt(1) == 1).isTrue();
            }
            var entered = new java.util.concurrent.CountDownLatch(1);
            var readEnded = new java.util.concurrent.CountDownLatch(1);
            var readFailure = new java.util.concurrent.atomic.AtomicReference<java.sql.SQLException>();
            var pending = executor.submit(() -> {
                var tx = new org.springframework.transaction.support.TransactionTemplate(manager);
                tx.setTimeout(30);
                tx.executeWithoutResult(status -> {
                    admission.boundCatalogTransaction();
                    quotaEntityManager.unwrap(org.hibernate.Session.class).doWork(connection -> {
                        org.assertj.core.api.Assertions.assertThat(connection.getNetworkTimeout()).isEqualTo(7000);
                        try (var blocked = connection.prepareStatement("select get_lock(?,25)")) {
                            blocked.setString(1, lock);
                            entered.countDown();
                            try {
                                blocked.executeQuery().close();
                            } catch (java.sql.SQLException failure) {
                                readFailure.set(failure);
                                throw failure;
                            } finally {
                                readEnded.countDown();
                            }
                        }
                    });
                });
            });
            org.assertj.core.api.Assertions.assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            // The driver's connection-failure handling can outlast the seven-second socket read.
            org.assertj.core.api.Assertions.assertThat(readEnded.await(16, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var causes = new java.util.ArrayList<Throwable>();
            for (Throwable cause = readFailure.get(); cause != null; cause = cause.getCause()) causes.add(cause);
            org.assertj.core.api.Assertions.assertThat(causes).anyMatch(java.net.SocketTimeoutException.class::isInstance);
            try (var release = blocker.prepareStatement("select release_lock(?)")) {
                release.setString(1, lock);
                release.executeQuery().close();
            }
            Throwable failure = org.assertj.core.api.Assertions.catchThrowable(
                    () -> pending.get(12, java.util.concurrent.TimeUnit.SECONDS));
            org.assertj.core.api.Assertions.assertThat(failure).isInstanceOf(java.util.concurrent.ExecutionException.class);
        } finally {
            executor.shutdownNow();
        }
        org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject("select 1", Integer.class)).isEqualTo(1);
    }

    @org.junit.jupiter.api.Test void blobLockTimeoutRetainsExistingCustody() throws Exception {
        byte[] bytes=image(222);
        var original=blobs.store(bytes);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var blocker=java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());
             var observer=java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(),"root",MYSQL.getPassword())) {
            blocker.setAutoCommit(false); long blockerId;
            try(var statement=blocker.createStatement();var row=statement.executeQuery("select connection_id()")){row.next();blockerId=row.getLong(1);}
            try(var lock=blocker.prepareStatement("select sha256 from storage_blobs where sha256=? for update")) {
                lock.setString(1,original.sha256()); try(var row=lock.executeQuery()){org.assertj.core.api.Assertions.assertThat(row.next()).isTrue();}
            }
            var pending=executor.submit(() -> blobs.store(bytes)); boolean observed=false;
            try(var query=observer.prepareStatement("select count(*) from performance_schema.data_lock_waits w join performance_schema.data_locks l on l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID join performance_schema.data_locks b on b.ENGINE_LOCK_ID=w.BLOCKING_ENGINE_LOCK_ID join performance_schema.threads t on t.THREAD_ID=b.THREAD_ID where l.OBJECT_SCHEMA=database() and l.OBJECT_NAME='storage_blobs' and t.PROCESSLIST_ID=?")) {
                query.setLong(1,blockerId); long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
                while(System.nanoTime()<deadline && !observed){try(var rows=query.executeQuery()){rows.next();observed=rows.getLong(1)>0;}if(!observed) Thread.sleep(50);}
                org.assertj.core.api.Assertions.assertThat(observed).as("MySQL reports blob lock contention").isTrue();
                var failure=org.assertj.core.api.Assertions.catchThrowable(() -> pending.get(12,java.util.concurrent.TimeUnit.SECONDS));
                org.assertj.core.api.Assertions.assertThat(failure).isInstanceOf(java.util.concurrent.ExecutionException.class);
                var causes=new java.util.ArrayList<String>();
                for(Throwable cause=failure;cause!=null;cause=cause.getCause()) causes.add(cause.getClass().getName());
                org.assertj.core.api.Assertions.assertThat(causes).anyMatch(name -> name.contains("Timeout") || name.contains("QueryInterrupted"));
            } finally {blocker.rollback();}
            org.assertj.core.api.Assertions.assertThat(blobs.read(original)).containsExactly(bytes);
            org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject("select count(*) from storage_blobs where sha256=? and ready=true",Long.class,original.sha256())).isEqualTo(1);
        } finally {executor.shutdownNow();}
    }
    @org.junit.jupiter.api.Test void identicalStoreWaitsForExistingBlobLockAndReusesTheSameBytes() throws Exception {
        byte[] bytes=image(221);
        var original=blobs.store(bytes);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var blocker=java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());
             var observer=java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(),"root",MYSQL.getPassword())) {
            blocker.setAutoCommit(false);
            long blockerId;
            try (var statement=blocker.createStatement();var row=statement.executeQuery("select connection_id()")) {
                row.next();blockerId=row.getLong(1);
            }
            try (var lock=blocker.prepareStatement("select sha256 from storage_blobs where sha256=? for update")) {
                lock.setString(1,original.sha256());
                try (var row=lock.executeQuery()) {org.assertj.core.api.Assertions.assertThat(row.next()).isTrue();}
            }
            var pending=executor.submit(() -> blobs.store(bytes));
            boolean observed=false;
            try (var query=observer.prepareStatement("select count(*) from performance_schema.data_lock_waits w join performance_schema.data_locks l on l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID join performance_schema.data_locks b on b.ENGINE_LOCK_ID=w.BLOCKING_ENGINE_LOCK_ID join performance_schema.threads t on t.THREAD_ID=b.THREAD_ID where l.OBJECT_SCHEMA=database() and l.OBJECT_NAME='storage_blobs' and t.PROCESSLIST_ID=?")) {
                query.setLong(1,blockerId);
                long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
                while(System.nanoTime()<deadline && !observed) {
                    try(var rows=query.executeQuery()) {rows.next();observed=rows.getLong(1)>0;}
                    if(!observed) Thread.sleep(50);
                }
                org.assertj.core.api.Assertions.assertThat(observed).as("MySQL reports a wait on storage_blobs").isTrue();
                org.assertj.core.api.Assertions.assertThat(pending.isDone()).isFalse();
            } finally {blocker.rollback();}
            org.assertj.core.api.Assertions.assertThat(pending.get(20,java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(original);
            org.assertj.core.api.Assertions.assertThat(blobs.read(original)).containsExactly(bytes);
            org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject("select count(*) from storage_blobs where sha256=?",Long.class,original.sha256())).isEqualTo(1);
        } finally {executor.shutdownNow();}
    }
    @org.junit.jupiter.api.Test void admissionLockTimeoutRollsBackReservation() throws Exception {
        long actor=987780L;
        var warm=admission.reserve(actor);admission.finish(warm);
        long before=jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?",Long.class,actor);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var blocker=java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());
             var observer=java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(),"root",MYSQL.getPassword())) {
            blocker.setAutoCommit(false);long blockerId;
            try(var statement=blocker.createStatement();var row=statement.executeQuery("select connection_id()")){row.next();blockerId=row.getLong(1);}
            try(var statement=blocker.createStatement();var row=statement.executeQuery("select scope_id from storage_upload_budgets where scope_id=0 for update")){
                org.assertj.core.api.Assertions.assertThat(row.next()).isTrue();
            }
            long started=System.nanoTime();var pending=executor.submit(() -> admission.reserve(actor));boolean observed=false;
            try(var query=observer.prepareStatement("select count(*) from performance_schema.data_lock_waits w join performance_schema.data_locks l on l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID join performance_schema.data_locks b on b.ENGINE_LOCK_ID=w.BLOCKING_ENGINE_LOCK_ID join performance_schema.threads t on t.THREAD_ID=b.THREAD_ID where l.OBJECT_SCHEMA=database() and l.OBJECT_NAME='storage_upload_budgets' and t.PROCESSLIST_ID=?")){
                query.setLong(1,blockerId);long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
                while(System.nanoTime()<deadline && !observed){try(var rows=query.executeQuery()){rows.next();observed=rows.getLong(1)>0;}if(!observed) Thread.sleep(50);}
                org.assertj.core.api.Assertions.assertThat(observed).as("MySQL must report real lock contention").isTrue();
                var failed=org.assertj.core.api.Assertions.catchThrowable(() -> pending.get(12,java.util.concurrent.TimeUnit.SECONDS));
                org.assertj.core.api.Assertions.assertThat(failed).isInstanceOf(java.util.concurrent.ExecutionException.class);
                var causes=new java.util.ArrayList<String>();
                for(Throwable cause=failed;cause!=null;cause=cause.getCause()) causes.add(cause.getClass().getName());
                System.out.println("BACK639_LOCK_TIMEOUT_CAUSES="+causes);
                org.assertj.core.api.Assertions.assertThat(causes).anyMatch(name -> name.contains("Timeout") || name.contains("QueryInterrupted"));
                org.assertj.core.api.Assertions.assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started)).isLessThan(12000);
            } finally {blocker.rollback();}
            org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?",Long.class,actor)).isEqualTo(before);
            org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?",Integer.class,actor)).isZero();
            org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=? and completed=false",Long.class,actor)).isZero();
        } finally {executor.shutdownNow();}
    }
    @org.junit.jupiter.api.Test void uppercaseConstraintIsEnforcedAfterFlywayEvolution() throws Exception {
        var a=upload.upload(88,com.jeepclub.backend.storage.core.domain.enums.MediaContext.IDENTITY_PROFILE,"88",image(88));
        var v=catalog.findVariant(a.mediaId(),"AVATAR_SMALL").orElseThrow();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update("update storage_media_variants set variant_code='avatar_small' where id=?",v.variantId()))
            .isInstanceOf(RuntimeException.class);
    }
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql:8.0.46");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",MYSQL::getJdbcUrl);r.add("spring.datasource.username",MYSQL::getUsername);
        r.add("spring.datasource.password",MYSQL::getPassword);r.add("spring.datasource.driver-class-name",() -> "com.mysql.cj.jdbc.Driver");
        r.add("spring.jpa.database-platform",() -> "org.hibernate.dialect.MySQLDialect");
        r.add("spring.jpa.hibernate.ddl-auto",() -> "validate");r.add("spring.flyway.enabled",() -> true);
    }
}
