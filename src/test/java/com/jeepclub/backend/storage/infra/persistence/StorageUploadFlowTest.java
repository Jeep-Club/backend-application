package com.jeepclub.backend.storage.infra.persistence;

import com.jeepclub.backend.storage.api.module.StorageConsumerPolicy;
import com.jeepclub.backend.storage.core.application.*;
import com.jeepclub.backend.storage.core.domain.enums.*;
import com.jeepclub.backend.storage.core.domain.model.*;
import com.jeepclub.backend.storage.core.repository.*;
import com.jeepclub.backend.storage.infra.persistence.adapter.*;
import com.jeepclub.backend.storage.infra.persistence.entity.MediaAssetEntity;
import com.jeepclub.backend.storage.infra.blob.LocalPhysicalBlobStore;
import com.jeepclub.backend.storage.infra.image.MediaImageProcessingAdapter;
import com.jeepclub.backend.platform.storage.properties.StorageProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import java.time.Instant;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import static org.assertj.core.api.Assertions.*;

@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(replace=org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)
@DataJpaTest(showSql=false,properties="storage.legacy-backfill.enabled=true") @ActiveProfiles("test")
@ContextConfiguration(classes=StorageUploadFlowTest.Configuration.class)
@Import({MediaCatalogRepositoryAdapter.class,BlobCatalogAdapter.class,LocalPhysicalBlobStore.class,MediaGovernanceAdapter.class,
    MediaImageProcessingAdapter.class,MediaUploadService.class,MediaResolutionService.class,MediaReferenceService.class,MediaAdministrationAdapter.class,BlobInspectionAdapter.class,LegacyBackfillAdapter.class,SqlUploadAdmission.class})
@Transactional(propagation=Propagation.NOT_SUPPORTED)
class StorageUploadFlowTest {
    @TestConfiguration @EntityScan(basePackageClasses=MediaAssetEntity.class)
    @org.springframework.data.jpa.repository.config.EnableJpaRepositories(basePackages="com.jeepclub.backend.storage.infra.persistence")
    static class Configuration {
        @Bean StorageProperties properties() throws Exception {
            var p=new StorageProperties();p.local().setRootDirectory(Files.createTempDirectory("storage-wave3-test-"));return p;
        }
        @Bean LegacyFixture legacySource() { return new LegacyFixture(); }
        @Bean SimpleMeterRegistry metrics() { return new SimpleMeterRegistry(); }
        @Bean java.time.Clock clock() { return java.time.Clock.systemUTC(); }
        @Bean StorageConsumerPolicy policy() { return new StorageConsumerPolicy() {
            public Context context() { return Context.IDENTITY_PROFILE; }
            public boolean mayUpload(long actor,String id) { return Long.toString(actor).equals(id); }
            public UploadIdentity uploadIdentity(long actor,String id) { return new UploadIdentity(actor,SubjectType.USER,actor); }
            public boolean mayAssociate(long actor,Asset asset,String id,String role) {return mayUpload(actor,id) && Long.valueOf(actor).equals(asset.ownerUserId());}
            public boolean mayDissociate(long actor,Reference ref) {return mayUpload(actor,ref.consumerId());}
            public boolean mayRead(long actor,Reference ref,boolean master) { return mayUpload(actor,ref.consumerId()); }
        }; }
    }
    static class LegacyFixture implements LegacyMediaSource {
        final java.util.concurrent.ConcurrentMap<String,byte[]> changes=new ConcurrentHashMap<>();
        final java.util.Set<String> missing=java.util.concurrent.ConcurrentHashMap.newKeySet();
        final java.util.concurrent.atomic.AtomicInteger reads=new java.util.concurrent.atomic.AtomicInteger();
        public byte[] read(String key) {
            reads.incrementAndGet();
            if(missing.contains(key)) throw new com.jeepclub.backend.shared.storage.exception.StorageObjectNotFoundException();
            return changes.getOrDefault(key,("legacy-fixture:"+key).getBytes(java.nio.charset.StandardCharsets.UTF_8)).clone();
        }
        public Metadata identify(byte[] bytes) {
            return new com.jeepclub.backend.storage.infra.blob.LegacyMediaSourceAdapter(org.mockito.Mockito.mock(com.jeepclub.backend.shared.storage.FileStorage.class)).identify(bytes);
        }
    }
    @Autowired UploadAdmission admission;
    @Autowired LegacyFixture legacySource;
    @Autowired MediaUploadService upload; @Autowired MediaResolutionService resolution;
    @Autowired BlobCatalog blobs; @Autowired PhysicalBlobStore physical; @Autowired MediaCatalogRepository catalog;
    @Autowired StorageProperties storageProperties;
    @Autowired MediaGovernance governance; @Autowired JdbcTemplate jdbc; @Autowired PlatformTransactionManager manager;
    @Autowired MediaAdministration admin; @Autowired MediaReferenceService references; @Autowired LegacyBackfill legacy; @Autowired BlobInspection inspection;
    @Test void readFailureBeforeChargeAndStoreReleasesReservation() {
        long actor=987614L;
        var warm=admission.reserve(987615L);admission.finish(warm);
        long globalBefore=jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=0",Long.class);
        var noStore=org.mockito.Mockito.mock(BlobCatalog.class);
        var service=new MediaUploadService(catalog,noStore,new MediaImageProcessingAdapter(new SimpleMeterRegistry()),governance,
            List.of(new Configuration().policy()),manager,new SimpleMeterRegistry(),admission,java.time.Clock.systemUTC());
        assertThatThrownBy(() -> service.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),() -> {throw new IllegalArgumentException("read fixture");}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),() -> {throw new IllegalArgumentException("read retry fixture");}))
            .isInstanceOf(IllegalArgumentException.class);
        org.mockito.Mockito.verifyNoInteractions(noStore);
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=? and charged=false and completed=true and accounted_bytes=0",Long.class,actor)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=0",Long.class)).isEqualTo(globalBefore);
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select charged_uploads from storage_upload_budgets where scope_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?",Integer.class,actor)).isZero();
    }
    @Test void failureAfterCommittedChargeBeforeStoreReleasesQuotaExactlyOnce() throws Exception {
        long actor=987716L;var captured=new java.util.concurrent.atomic.AtomicReference<UploadAdmission.Permit>();
        UploadAdmission failing=new UploadAdmission() {
            public Permit reserve(long id) { var p=admission.reserve(id);captured.set(p);return p; }
            public void charge(Permit p,long size) { admission.charge(p,size);throw new IllegalStateException("charge response lost"); }
            public void recordPlannedBlobs(Permit p,java.util.List<PlannedBlob> b) { admission.recordPlannedBlobs(p,b); }
            public void finishInCatalogTransaction(Permit p,long id) { admission.finishInCatalogTransaction(p,id); }
            public void abortBeforeStore(Permit p) { admission.abortBeforeStore(p); }
            public void finish(Permit p) { admission.finish(p); }
        };
        var noStore=org.mockito.Mockito.mock(BlobCatalog.class);
        var service=new MediaUploadService(catalog,noStore,new MediaImageProcessingAdapter(new SimpleMeterRegistry()),governance,
            List.of(new Configuration().policy()),manager,new SimpleMeterRegistry(),failing,java.time.Clock.systemUTC());
        var warm=admission.reserve(987718L);admission.finish(warm);
        long before=jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=0",Long.class);
        assertThatThrownBy(() -> service.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),image(414)))
            .isInstanceOf(IllegalStateException.class).hasMessage("charge response lost");
        org.mockito.Mockito.verifyNoInteractions(noStore);
        admission.abortBeforeStore(captured.get());
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=0",Long.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select charged_uploads from storage_upload_budgets where scope_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?",Integer.class,actor)).isZero();
    }
    @Test void failureAfterCommittedPlanPreservesIntentButReleasesQuota() throws Exception {
        long actor=987719L;
        UploadAdmission failing=new UploadAdmission() {
            public Permit reserve(long id) { return admission.reserve(id); }
            public void charge(Permit p,long size) { admission.charge(p,size); }
            public void recordPlannedBlobs(Permit p,java.util.List<PlannedBlob> b) { admission.recordPlannedBlobs(p,b);throw new IllegalStateException("plan response lost"); }
            public void finishInCatalogTransaction(Permit p,long id) { admission.finishInCatalogTransaction(p,id); }
            public void abortBeforeStore(Permit p) { admission.abortBeforeStore(p); }
            public void finish(Permit p) { admission.finish(p); }
        };
        var noStore=org.mockito.Mockito.mock(BlobCatalog.class);
        var service=new MediaUploadService(catalog,noStore,new MediaImageProcessingAdapter(new SimpleMeterRegistry()),governance,
            List.of(new Configuration().policy()),manager,new SimpleMeterRegistry(),failing,java.time.Clock.systemUTC());
        assertThatThrownBy(() -> service.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),image(415)))
            .isInstanceOf(IllegalStateException.class).hasMessage("plan response lost");
        org.mockito.Mockito.verifyNoInteractions(noStore);
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_planned_blobs p join storage_upload_permits u on u.id=p.permit_id where u.actor_user_id=? and u.completed=true and u.accounted_bytes=0",Long.class,actor)).isPositive();
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select charged_uploads from storage_upload_budgets where scope_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?",Integer.class,actor)).isZero();
    }
    @Test void retainedLimitIsRecheckedAfterMultipleReservations() {
        long actor=987717L;
        var limited=new SqlUploadAdmission(emForQuota(),manager,64L*1024*1024,100L*1024*1024,30,2,1);
        var first=limited.reserve(actor);var second=limited.reserve(actor);
        limited.charge(first,1000);
        assertThatThrownBy(() -> limited.charge(second,1000)).isInstanceOf(UploadAdmission.LimitExceeded.class);
        limited.abortBeforeStore(second);limited.finish(first);
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?",Long.class,actor)).isEqualTo(1000);
        assertThat(jdbc.queryForObject("select charged_uploads from storage_upload_budgets where scope_id=?",Long.class,actor)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?",Integer.class,actor)).isZero();
    }
    @Test void storePortFailureWithNonWritingMockRetainsChargedQuota() throws Exception {
        long actor=987611L;
        var noWrite=org.mockito.Mockito.mock(BlobCatalog.class);
        org.mockito.Mockito.when(noWrite.store(org.mockito.ArgumentMatchers.any())).thenThrow(new IllegalStateException("before write fixture"));
        var service=new MediaUploadService(catalog,noWrite,new MediaImageProcessingAdapter(new SimpleMeterRegistry()),governance,
            List.of(new Configuration().policy()),manager,new SimpleMeterRegistry(),admission,java.time.Clock.systemUTC());
        long before=jdbc.queryForObject("select count(*) from storage_blobs",Long.class);
        assertThatThrownBy(() -> service.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),image(411)))
            .isInstanceOf(IllegalStateException.class).hasMessage("before write fixture");
        assertThat(jdbc.queryForObject("select count(*) from storage_media_assets where uploaded_by_user_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from storage_blobs",Long.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=? and charged=true and completed=true and accounted_bytes>0",Long.class,actor)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?",Long.class,actor)).isPositive();
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?",Integer.class,actor)).isZero();
    }
    @Test void failureAfterVerifiedBlobStoreRetainsCustodyAndChargedQuota() throws Exception {
        long actor=987612L;var saved=new java.util.concurrent.atomic.AtomicReference<BlobCatalog.Blob>();
        BlobCatalog uncertain=new BlobCatalog() {
            public Blob store(byte[] bytes) {saved.set(blobs.store(bytes));throw new IllegalStateException("after write fixture");}
            public void bind(Long id,Blob blob) {blobs.bind(id,blob);}
            public Optional<Blob> findByVariant(Long id) {return blobs.findByVariant(id);}
            public byte[] read(Blob blob) {return blobs.read(blob);}
        };
        var service=new MediaUploadService(catalog,uncertain,new MediaImageProcessingAdapter(new SimpleMeterRegistry()),governance,
            List.of(new Configuration().policy()),manager,new SimpleMeterRegistry(),admission,java.time.Clock.systemUTC());
        assertThatThrownBy(() -> service.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),image(412)))
            .isInstanceOf(IllegalStateException.class).hasMessage("after write fixture");
        assertThat(saved.get()).isNotNull();assertThat(blobs.read(saved.get())).isNotEmpty();
        assertThat(jdbc.queryForObject("select count(*) from storage_media_assets where uploaded_by_user_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=? and charged=true and completed=true and accounted_bytes>0",Long.class,actor)).isEqualTo(1);
    }
    @Test void failedPhysicalStoreLeavesUnreadyCustodyRecordAndChargedQuota() throws Exception {
        long actor=987613L;
        var provider=org.mockito.Mockito.mock(PhysicalBlobStore.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("provider fixture")).when(provider).putVerified(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.any());
        var adapter=new BlobCatalogAdapter(quotaEntityManager,provider,manager);
        var service=new MediaUploadService(catalog,adapter,new MediaImageProcessingAdapter(new SimpleMeterRegistry()),governance,
            List.of(new Configuration().policy()),manager,new SimpleMeterRegistry(),admission,java.time.Clock.systemUTC());
        long before=jdbc.queryForObject("select count(*) from storage_blobs where ready=false",Long.class);
        assertThatThrownBy(() -> service.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),image(413)))
            .isInstanceOf(IllegalStateException.class).hasMessage("provider fixture");
        assertThat(jdbc.queryForObject("select count(*) from storage_blobs where ready=false",Long.class)).isEqualTo(before+1);
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_planned_blobs p join storage_upload_permits u on u.id=p.permit_id join storage_blobs b on b.sha256=p.sha256 where u.actor_user_id=? and b.ready=false",Long.class,actor)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from storage_media_assets where uploaded_by_user_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=? and charged=true and completed=true and accounted_bytes>0",Long.class,actor)).isEqualTo(1);
    }
    @Test void finishFailureRollsBackCatalogAndRetryKeepsBlobCustody() throws Exception {
        long actor=987601L;
        UploadAdmission failing=new UploadAdmission() {
            public Permit reserve(long id) { return admission.reserve(id); }
            public void charge(Permit permit,long size) { admission.charge(permit,size); }
            public void recordPlannedBlobs(Permit permit,java.util.List<PlannedBlob> blobs) { admission.recordPlannedBlobs(permit,blobs); }
            public void finishInCatalogTransaction(Permit permit,long mediaId) { admission.finishInCatalogTransaction(permit,mediaId); throw new IllegalStateException("finish fixture"); }
            public void abortBeforeStore(Permit permit) { admission.abortBeforeStore(permit); }
            public void finish(Permit permit) { admission.finish(permit); }
        };
        var service=new MediaUploadService(catalog,blobs,new MediaImageProcessingAdapter(new SimpleMeterRegistry()),governance,
            List.of(new Configuration().policy()),manager,new SimpleMeterRegistry(),failing,java.time.Clock.systemUTC());
        byte[] bytes=image(17);
        assertThatThrownBy(() -> service.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),bytes)).isInstanceOf(IllegalStateException.class).hasMessage("finish fixture");
        assertThat(jdbc.queryForObject("select count(*) from storage_media_assets where uploaded_by_user_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from storage_media_variants v join storage_media_assets a on a.id=v.media_id where a.uploaded_by_user_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=? and charged=true and completed=true",Long.class,actor)).isEqualTo(1);
        long retained=jdbc.queryForObject("select count(*) from storage_blobs where ready=true",Long.class);
        assertThat(retained).isGreaterThan(0);
        var master=new MediaImageProcessingAdapter(new SimpleMeterRegistry()).process(bytes,MediaContext.IDENTITY_PROFILE).images().get(0);
        assertThat(physical.readVerified(BlobCatalogAdapter.digest(master.bytes()),master.bytes().length)).containsExactly(master.bytes());
        var result=upload.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),bytes);
        assertThat(result.mediaId()).isPositive();
        assertThat(jdbc.queryForObject("select count(*) from storage_media_assets where uploaded_by_user_id=?",Long.class,actor)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from storage_blobs where ready=true",Long.class)).isEqualTo(retained);
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?",Integer.class,actor)).isZero();
    }
    @Test void successCommitsPermitWithCatalogWithoutPostCommitFinish() throws Exception {
        long actor=987602L;
        var finishCalls=new java.util.concurrent.atomic.AtomicInteger();
        UploadAdmission observed=new UploadAdmission() {
            public Permit reserve(long id) { return admission.reserve(id); }
            public void charge(Permit permit,long size) { admission.charge(permit,size); }
            public void recordPlannedBlobs(Permit permit,java.util.List<PlannedBlob> blobs) { admission.recordPlannedBlobs(permit,blobs); }
            public void finishInCatalogTransaction(Permit permit,long mediaId) { admission.finishInCatalogTransaction(permit,mediaId); }
            public void abortBeforeStore(Permit permit) { admission.abortBeforeStore(permit); }
            public void finish(Permit permit) { finishCalls.incrementAndGet(); throw new IllegalStateException("post commit fixture"); }
        };
        var service=new MediaUploadService(catalog,blobs,new MediaImageProcessingAdapter(new SimpleMeterRegistry()),governance,
            List.of(new Configuration().policy()),manager,new SimpleMeterRegistry(),observed,java.time.Clock.systemUTC());
        var result=service.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),image(18));
        assertThat(catalog.findAsset(result.mediaId())).isPresent();
        assertThat(catalog.findVariant(result.mediaId(),"MASTER")).isPresent();
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=? and charged=true and completed=true",Long.class,actor)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select catalog_asset_id from storage_upload_permits where actor_user_id=?",Long.class,actor)).isEqualTo(result.mediaId());
        assertThat(finishCalls.get()).isZero();
    }
    @Test void compensatedPreWriteRetryReusesOnlyTheSameImmutableIntents() {
        long actor = 987642L;
        var identity = new UploadAdmission.RequestIdentity("5".repeat(64), "6".repeat(64), "7".repeat(64));
        var plan = List.of(new UploadAdmission.PlannedBlob("8".repeat(64), 1024));
        var first = admission.reserve(actor, identity).permit();
        admission.charge(first, 1024);
        admission.recordPlannedBlobs(first, plan);
        admission.abortBeforeStore(first);
        var retry = admission.reserve(actor, identity).permit();
        assertThat(retry.id()).isEqualTo(first.id());
        assertThat(retry.executionId()).isNotEqualTo(first.executionId());
        admission.charge(retry, 1024);
        assertThatThrownBy(() -> admission.recordPlannedBlobs(retry, List.of(new UploadAdmission.PlannedBlob("9".repeat(64), 1024))))
                .isInstanceOf(IllegalStateException.class);
        admission.recordPlannedBlobs(retry, plan);
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_planned_blobs where permit_id=?", Long.class, first.id()))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("select charged_uploads from storage_upload_budgets where scope_id=?", Long.class, actor))
                .isEqualTo(1);
        admission.abortBeforeStore(retry);
    }

    @Test void staleExecutionCannotMutateReadmittedPermit() {
        long actor = 987641L;
        var identity = new UploadAdmission.RequestIdentity("d".repeat(64), "e".repeat(64), "f".repeat(64));
        var stale = admission.reserve(actor, identity).permit();
        admission.abortBeforeStore(stale);
        var current = admission.reserve(actor, identity).permit();
        assertThat(current.id()).isEqualTo(stale.id());
        assertThat(current.executionId()).isNotEqualTo(stale.executionId());
        assertThatCode(() -> UUID.fromString(current.executionId())).doesNotThrowAnyException();
        assertThatThrownBy(() -> admission.charge(stale, 1000)).isInstanceOf(IllegalStateException.class);
        admission.charge(current, 1000);
        var planned = List.of(new UploadAdmission.PlannedBlob("1".repeat(64), 1000));
        assertThatThrownBy(() -> admission.recordPlannedBlobs(stale, planned)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(status ->
                admission.finishInCatalogTransaction(stale, 1L))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> admission.finish(stale)).isInstanceOf(IllegalStateException.class);
        admission.abortBeforeStore(stale);
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?", Integer.class, actor)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?", Long.class, actor)).isEqualTo(1000);
        assertThat(jdbc.queryForObject("select charged_uploads from storage_upload_budgets where scope_id=?", Long.class, actor)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_planned_blobs where permit_id=?", Long.class, current.id())).isZero();
        admission.abortBeforeStore(current);
    }

    @Test void rolledBackReadmissionCompensationCannotAbortNewExecution() {
        long actor = 987634L;
        var identity = new UploadAdmission.RequestIdentity("1".repeat(64), "2".repeat(64), "3".repeat(64));
        var original = admission.reserve(actor, identity).permit();
        admission.abortBeforeStore(original);
        long globalBefore = jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=0", Long.class);
        var transactions = new java.util.concurrent.atomic.AtomicInteger();
        var commits = new java.util.concurrent.atomic.AtomicInteger();
        var survivor = new java.util.concurrent.atomic.AtomicReference<UploadAdmission.Permit>();
        var uncertain = new PlatformTransactionManager() {
            public org.springframework.transaction.TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition definition) {
                if (transactions.incrementAndGet() == 4) survivor.set(admission.reserve(actor, identity).permit());
                return manager.getTransaction(definition);
            }
            public void commit(org.springframework.transaction.TransactionStatus status) {
                if (commits.incrementAndGet() == 3) {
                    manager.rollback(status);
                    throw new org.springframework.transaction.TransactionSystemException("readmission acknowledgement lost");
                }
                manager.commit(status);
            }
            public void rollback(org.springframework.transaction.TransactionStatus status) { manager.rollback(status); }
        };
        var adapter = new SqlUploadAdmission(emForQuota(), uncertain, 64L * 1024 * 1024, 10L * 1024 * 1024 * 1024, 30, 2, 1000);
        assertThatThrownBy(() -> adapter.reserve(actor, identity))
                .isInstanceOf(org.springframework.transaction.TransactionSystemException.class)
                .hasMessage("readmission acknowledgement lost");
        assertThat(transactions.get()).isEqualTo(4);
        assertThat(survivor.get()).isNotNull();
        assertThat(survivor.get().id()).isEqualTo(original.id());
        assertThat(survivor.get().executionId()).isNotEqualTo(original.executionId());
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?", Integer.class, actor)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?", Long.class, actor)).isEqualTo(20L * 1024 * 1024);
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=0", Long.class)).isEqualTo(globalBefore + 20L * 1024 * 1024);
        assertThat(jdbc.queryForObject("select charged_uploads from storage_upload_budgets where scope_id=?", Long.class, actor)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_planned_blobs where permit_id=?", Long.class, original.id())).isZero();
        admission.charge(survivor.get(), 1000);
        admission.abortBeforeStore(survivor.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void missingReservationAcknowledgementRecoversOnlyTheConfirmedReservation(boolean committed) {
        long actor = committed ? 987631L : 987632L;
        admission.abortBeforeStore(admission.reserve(actor));
        long usedBefore = jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=0", Long.class);
        var commits = new java.util.concurrent.atomic.AtomicInteger();
        var uncertainReservation = new org.springframework.transaction.PlatformTransactionManager() {
            @Override
            public org.springframework.transaction.TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition definition) {
                return manager.getTransaction(definition);
            }

            @Override
            public void commit(org.springframework.transaction.TransactionStatus status) {
                // Two independent budget checks precede the reservation transaction.
                if (commits.incrementAndGet() != 3) {
                    manager.commit(status);
                    return;
                }
                if (committed) manager.commit(status);
                else manager.rollback(status);
                throw new org.springframework.transaction.TransactionSystemException("Fixture lost reservation acknowledgement");
            }

            @Override
            public void rollback(org.springframework.transaction.TransactionStatus status) {
                manager.rollback(status);
            }
        };
        var uncertainAdmission = new SqlUploadAdmission(emForQuota(), uncertainReservation,
                64L * 1024 * 1024, 10L * 1024 * 1024 * 1024, 30, 2, 1000);
        var identity = new UploadAdmission.RequestIdentity("a".repeat(64), "b".repeat(64), "c".repeat(64));
        assertThatThrownBy(() -> uncertainAdmission.reserve(actor, identity))
                .isInstanceOf(org.springframework.transaction.TransactionSystemException.class)
                .hasMessage("Fixture lost reservation acknowledgement");
        assertThat(commits.get()).isEqualTo(4);
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=? and completed=true and charged=false and accounted_bytes=0",
                Long.class, actor)).isEqualTo(committed ? 2 : 1);
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?", Integer.class, actor)).isZero();
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?", Long.class, actor)).isZero();
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=0", Long.class)).isEqualTo(usedBefore);
        assertThat(jdbc.queryForObject("""
                select count(*) from storage_upload_planned_blobs p join storage_upload_permits u on u.id=p.permit_id
                where u.actor_user_id=?
                """, Long.class, actor)).isZero();
        var retry = admission.reserve(actor, identity);
        assertThat(retry.confirmedMediaId()).isNull();
        assertThat(retry.permit()).isNotNull();
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=? and request_key_hash=?",
                Long.class, actor, identity.keyHash())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?", Integer.class, actor)).isEqualTo(1);
        admission.abortBeforeStore(retry.permit());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void missingCommitAcknowledgementKeepsCustodyWithEitherDatabaseOutcome(boolean committed) throws Exception {
        long actor = committed ? 987629L : 987630L;
        var uncertainCommit = new org.springframework.transaction.PlatformTransactionManager() {
            @Override
            public org.springframework.transaction.TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition definition) {
                return manager.getTransaction(definition);
            }

            @Override
            public void commit(org.springframework.transaction.TransactionStatus status) {
                if (committed) {
                    manager.commit(status);
                } else {
                    manager.rollback(status);
                }
                throw new org.springframework.transaction.TransactionSystemException("Fixture lost commit acknowledgement");
            }

            @Override
            public void rollback(org.springframework.transaction.TransactionStatus status) {
                manager.rollback(status);
            }
        };
        var service = new MediaUploadService(catalog, blobs, new MediaImageProcessingAdapter(new SimpleMeterRegistry()),
                governance, List.of(new Configuration().policy()), uncertainCommit, new SimpleMeterRegistry(),
                admission, java.time.Clock.systemUTC());
        byte[] bytes = image(180);
        var options = MediaImageProcessor.Options.defaults();
        String key = "missing-catalog-ack";
        assertThatThrownBy(() -> service.upload(actor, MediaContext.IDENTITY_PROFILE, Long.toString(actor), () -> bytes, options, key))
                .isInstanceOf(IllegalStateException.class).hasMessage("Upload transaction outcome unavailable");

        Long assetId = jdbc.queryForObject("select catalog_asset_id from storage_upload_permits where actor_user_id=? and completed=true and charged=true",
                Long.class, actor);
        if (committed) {
            assertThat(assetId).isNotNull();
            assertThat(catalog.findAsset(assetId)).isPresent();
            assertThat(catalog.findVariant(assetId, "MASTER")).isPresent();
            assertThat(catalog.findVariant(assetId, "AVATAR_SMALL")).isPresent();
            assertThat(catalog.findVariant(assetId, "PROFILE_PREVIEW")).isPresent();
            assertThat(jdbc.queryForObject("select count(*) from storage_media_references where media_id=?", Long.class, assetId)).isZero();
            assertThatThrownBy(() -> resolution.resolve(actor, assetId, Long.MAX_VALUE, "AVATAR_SMALL"))
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(upload.upload(actor, MediaContext.IDENTITY_PROFILE, Long.toString(actor), () -> bytes, options, key).mediaId())
                    .isEqualTo(assetId);
        } else {
            assertThatThrownBy(() -> upload.upload(actor, MediaContext.IDENTITY_PROFILE, Long.toString(actor), () -> bytes, options, key))
                    .isInstanceOf(IllegalStateException.class).hasMessage("Upload transaction outcome unavailable");
            assertThat(assetId).isNull();
            assertThat(jdbc.queryForObject("select count(*) from storage_media_assets where uploaded_by_user_id=?", Long.class, actor)).isZero();
        }
        assertThat(jdbc.queryForObject("""
                select count(*) from storage_upload_planned_blobs p
                join storage_upload_permits u on u.id=p.permit_id
                join storage_blobs b on b.sha256=p.sha256
                where u.actor_user_id=? and b.ready=true and b.size_bytes=p.size_bytes
                """, Long.class, actor)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=?", Integer.class, actor)).isZero();
        assertThat(jdbc.queryForObject("select charged_uploads from storage_upload_budgets where scope_id=?", Long.class, actor)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=?", Long.class, actor))
                .isEqualTo(jdbc.queryForObject("select accounted_bytes from storage_upload_permits where actor_user_id=?", Long.class, actor));
    }

    @Test void concurrentIdenticalKeyStartsOnlyOneCodecAndReturnsTheConfirmedAsset() throws Exception {
        long actor = 987633L;
        byte[] bytes = image(181);
        var options = MediaImageProcessor.Options.defaults();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var processor = new MediaImageProcessingAdapter(new SimpleMeterRegistry());
        MediaImageProcessor blocked = (input, context) -> {
            calls.incrementAndGet();
            entered.countDown();
            try {
                if (!release.await(8, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Fixture codec timeout");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            return processor.process(input, context);
        };
        var service = new MediaUploadService(catalog, blobs, blocked, governance, List.of(new Configuration().policy()),
                manager, new SimpleMeterRegistry(), admission, java.time.Clock.systemUTC());
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var original = executor.submit(() -> service.upload(actor, MediaContext.IDENTITY_PROFILE, Long.toString(actor),
                    () -> bytes, options, "concurrent-key"));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> service.upload(actor, MediaContext.IDENTITY_PROFILE, Long.toString(actor),
                    () -> bytes, options, "concurrent-key"))
                    .isInstanceOf(IllegalStateException.class).hasMessage("Upload transaction outcome unavailable");
            release.countDown();
            var result = original.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(service.upload(actor, MediaContext.IDENTITY_PROFILE, Long.toString(actor),
                    () -> bytes, options, "concurrent-key")).isEqualTo(result);
            assertThat(calls.get()).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=?", Long.class, actor)).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from storage_media_assets where uploaded_by_user_id=?", Long.class, actor)).isEqualTo(1);
            assertThat(jdbc.queryForObject("select charged_uploads from storage_upload_budgets where scope_id=?", Long.class, actor)).isEqualTo(1);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test void concurrentUploadsCompleteTheirOwnPermitsWhileSharingBytes() throws Exception {
        byte[] bytes=image(19);
        var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            var first=pool.submit(() -> { start.await(); return upload.upload(987603,MediaContext.IDENTITY_PROFILE,"987603",bytes); });
            var second=pool.submit(() -> { start.await(); return upload.upload(987604,MediaContext.IDENTITY_PROFILE,"987604",bytes); });
            start.countDown();var a=first.get(30,TimeUnit.SECONDS);var b=second.get(30,TimeUnit.SECONDS);
            assertThat(a.mediaId()).isNotEqualTo(b.mediaId());
            var av=catalog.findVariant(a.mediaId(),"MASTER").orElseThrow();var bv=catalog.findVariant(b.mediaId(),"MASTER").orElseThrow();
            assertThat(blobs.findByVariant(av.variantId())).isEqualTo(blobs.findByVariant(bv.variantId()));
            assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id in (?,?) and charged=true and completed=true",Long.class,987603L,987604L)).isEqualTo(2);
        } finally {pool.shutdownNow();}
    }
    @Test void failedCleanupPreservesOriginalErrorAndOpenPermitForRecovery() {
        long actor=987605L;var permitRef=new java.util.concurrent.atomic.AtomicReference<UploadAdmission.Permit>();
        UploadAdmission failing=new UploadAdmission() {
            public Permit reserve(long id) { var permit=admission.reserve(id);permitRef.set(permit);return permit; }
            public void charge(Permit permit,long size) { admission.charge(permit,size); }
            public void recordPlannedBlobs(Permit permit,java.util.List<PlannedBlob> blobs) { admission.recordPlannedBlobs(permit,blobs); }
            public void finishInCatalogTransaction(Permit permit,long mediaId) { admission.finishInCatalogTransaction(permit,mediaId); }
            public void abortBeforeStore(Permit permit) { throw new IllegalStateException("cleanup fixture"); }
            public void finish(Permit permit) { throw new IllegalStateException("cleanup fixture"); }
        };
        var service=new MediaUploadService(catalog,blobs,new MediaImageProcessingAdapter(new SimpleMeterRegistry()),governance,
            List.of(new Configuration().policy()),manager,new SimpleMeterRegistry(),failing,java.time.Clock.systemUTC());
        try {
            assertThatThrownBy(() -> service.upload(actor,MediaContext.IDENTITY_PROFILE,Long.toString(actor),() -> {throw new IllegalArgumentException("read fixture");}))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("read fixture")
                .satisfies(error -> assertThat(error.getSuppressed()).hasSize(1));
            assertThat(jdbc.queryForObject("select count(*) from storage_media_assets where uploaded_by_user_id=?",Long.class,actor)).isZero();
            assertThat(jdbc.queryForObject("select count(*) from storage_upload_permits where actor_user_id=? and charged=false and completed=false",Long.class,actor)).isEqualTo(1);
        } finally { if(permitRef.get()!=null) admission.finish(permitRef.get()); }
    }
    @Test void reconciliationReportsMissingPhysicalBlob(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path quarantine) throws Exception {
        byte[] bytes = "missing-fixture-reconciliation".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var blob = blobs.store(bytes);
        var canonical = storageProperties.local().rootDirectory().resolve(blob.storageKey());
        Files.move(canonical, quarantine.resolve(canonical.getFileName()));

        String previous = jdbc.queryForObject(
                "select max(sha256) from storage_blobs where sha256 < ?", String.class, blob.sha256());
        String cursor = previous == null ? "" : previous;
        assertThatThrownBy(() -> blobs.read(blob))
                .isInstanceOf(com.jeepclub.backend.shared.storage.exception.StorageObjectNotFoundException.class);
        assertThat(inspection.inspect(cursor, 1).items()).singleElement().satisfies(item -> {
            assertThat(item.digest()).isEqualTo(blob.sha256());
            assertThat(item.state()).isEqualTo("MISSING_OR_CORRUPT");
        });

        assertThat(blobs.store(bytes)).isEqualTo(blob);
        assertThat(blobs.read(blob)).containsExactly(bytes);
        assertThat(inspection.inspect(cursor, 1).items()).singleElement().satisfies(item -> {
            assertThat(item.digest()).isEqualTo(blob.sha256());
            assertThat(item.state()).isEqualTo("UNREFERENCED_RETAINED");
        });
    }
    @Test void administrativeSearchCombinesFiltersAndDetailPagesWithoutExposingLocation() throws Exception {
        var first=upload.upload(888,MediaContext.IDENTITY_PROFILE,"888",image(888));
        var second=upload.upload(889,MediaContext.IDENTITY_PROFILE,"889",image(889));
        long active=attach(888,first.mediaId(),MediaContext.IDENTITY_PROFILE,"888","PHOTO");
        long historical=positionedAttach(888,first.mediaId(),1);
        var ref=catalog.findReference(historical).orElseThrow();
        catalog.endReference(ref.end(Instant.now(),888L,"REPLACED"),new MediaAuditContext(MediaActorKind.USER,888L,Instant.now(),null));
        var asset=catalog.findAsset(first.mediaId()).orElseThrow();
        var master=catalog.findVariant(first.mediaId(),"MASTER").orElseThrow();
        var filter=new MediaAdministration.Search(0,20,MediaContext.IDENTITY_PROFILE,null,888L,888L,
                asset.createdAt().minusSeconds(1),asset.createdAt().plusSeconds(1),master.mimeType(),
                MediaAdministration.Usage.ACTIVE,"VISIBLE",MediaPhysicalState.PRESENT);
        var stats=quotaEntityManager.getEntityManagerFactory().unwrap(org.hibernate.SessionFactory.class).getStatistics();
        boolean previous=stats.isStatisticsEnabled();stats.setStatisticsEnabled(true);stats.clear();
        try {
            assertThat(admin.search(filter)).extracting(MediaAdministration.Entry::mediaId).containsExactly(first.mediaId());
            assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
        } finally {stats.setStatisticsEnabled(previous);}
        var detail=admin.detail(first.mediaId(),0,0,1);
        assertThat(detail.variants()).hasSize(1);assertThat(detail.nextVariantId()).isNotNull();
        assertThat(detail.references()).hasSize(1);assertThat(detail.nextReferenceId()).isNotNull();
        var next=admin.detail(first.mediaId(),detail.nextVariantId(),detail.nextReferenceId(),1);
        assertThat(next.references()).singleElement().satisfies(r -> assertThat(r.unlinkedAt()).isNotNull());
        assertThat(detail.toString()).doesNotContain(master.storageKey(),master.checksum(),"receivedSha256","internalNote");
        assertThat(admin.search(new MediaAdministration.Search(first.mediaId(),20,MediaContext.IDENTITY_PROFILE,null,null,null,null,null,null,
                MediaAdministration.Usage.UNREFERENCED,null,null))).extracting(MediaAdministration.Entry::mediaId).contains(second.mediaId());
        catalog.endReference(catalog.findReference(active).orElseThrow().end(Instant.now(),888L,"REPLACED"),
                new MediaAuditContext(MediaActorKind.USER,888L,Instant.now(),null));
        assertThat(admin.search(new MediaAdministration.Search(0,20,MediaContext.IDENTITY_PROFILE,null,888L,null,null,null,null,
                MediaAdministration.Usage.HISTORICAL_ONLY,null,null))).extracting(MediaAdministration.Entry::mediaId).containsExactly(first.mediaId());
        assertThatThrownBy(() -> admin.detail(Long.MAX_VALUE,0,0,20))
                .isInstanceOf(com.jeepclub.backend.shared.storage.exception.StorageObjectNotFoundException.class);
    }
    @Test void administrativeSearchKeepsQueryCountBoundedAcrossMultiplePages() {
        var values=new ArrayList<Object[]>();
        for(int i=0;i<250;i++) values.add(new Object[]{"BULK_"+i});
        jdbc.batchUpdate("insert into storage_media_assets (origin,source_context,source_record_id,uploaded_by_user_id,owner_user_id,subject_type,purpose,classification,physical_state,created_at,updated_at,version) values ('UPLOAD','IDENTITY_PROFILE',?,990001,990001,'UNKNOWN','PHOTO','CLASSIFIED','PRESENT',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)",values);
        jdbc.update("insert into storage_media_control (media_id,received_sha256,state,retention_sensitive,legal_hold,discarded,version) select id,?,'VISIBLE',false,false,false,0 from storage_media_assets where uploaded_by_user_id=990001","a".repeat(64));
        var stats=quotaEntityManager.getEntityManagerFactory().unwrap(org.hibernate.SessionFactory.class).getStatistics();
        boolean previous=stats.isStatisticsEnabled();stats.setStatisticsEnabled(true);stats.clear();
        try {
            var ids=new ArrayList<Long>();long after=0;
            for(int page=0;page<3;page++) {
                var result=admin.search(new MediaAdministration.Search(after,100,MediaContext.IDENTITY_PROFILE,null,990001L,null,null,null,null,null,null,null));
                assertThat(result).hasSize(page<2 ? 100 : 50);
                ids.addAll(result.stream().map(MediaAdministration.Entry::mediaId).toList());after=result.get(result.size()-1).mediaId();
            }
            assertThat(ids).hasSize(250).doesNotHaveDuplicates().isSorted();
            assertThat(stats.getPrepareStatementCount()).isEqualTo(3);
        } finally {stats.setStatisticsEnabled(previous);}
    }
    long attach(long actor,long media,MediaContext context,String resource,String role) {
        return new TransactionTemplate(manager).execute(s -> references.associate(actor,media,context,resource,role));
    }
    long positionedAttach(long actor,long media,Integer position) {
        return new TransactionTemplate(manager).execute(s->references.associate(actor,media,MediaContext.IDENTITY_PROFILE,Long.toString(actor),"GALLERY",position));
    }
    @Test void orderedGallerySupportsReplacementAndIndependentPositions() throws Exception {
        var a=upload.upload(201,MediaContext.IDENTITY_PROFILE,"201",image(201));
        var b=upload.upload(201,MediaContext.IDENTITY_PROFILE,"201",image(202));
        var c=upload.upload(201,MediaContext.IDENTITY_PROFILE,"201",image(203));
        long zero=positionedAttach(201,a.mediaId(),0),one=positionedAttach(201,b.mediaId(),1),two=positionedAttach(201,c.mediaId(),2);
        assertThat(jdbc.queryForList("select position from storage_media_references where consumer_id='201' and role='GALLERY' and unlinked_at is null order by position",Integer.class)).containsExactly(0,1,2);
        assertThat(positionedAttach(201,b.mediaId(),1)).isEqualTo(one);
        long repeatedAsset=positionedAttach(201,a.mediaId(),3);
        assertThat(repeatedAsset).isNotEqualTo(zero);
        var d=upload.upload(201,MediaContext.IDENTITY_PROFILE,"201",image(204));
        long replacement=new TransactionTemplate(manager).execute(s->references.replace(201,one,d.mediaId(),MediaContext.IDENTITY_PROFILE,"201","GALLERY",1));
        assertThat(catalog.findReference(replacement).orElseThrow().position()).isEqualTo(1);
        var history=catalog.findReference(one).orElseThrow();
        assertThat(history.position()).isEqualTo(1);assertThat(history.unlinkReasonCode()).isEqualTo("REPLACED");
        assertThat(history.isCurrent()).isFalse();assertThat(catalog.findReference(two).orElseThrow().isCurrent()).isTrue();
        assertThat(positionedAttach(201,b.mediaId(),1)).isNotEqualTo(one);
        assertThatThrownBy(()->new TransactionTemplate(manager).execute(s->references.replace(201,one,d.mediaId(),MediaContext.IDENTITY_PROFILE,"201","GALLERY",1)))
            .isInstanceOfAny(jakarta.persistence.OptimisticLockException.class,org.springframework.orm.ObjectOptimisticLockingFailureException.class);
    }
    @Test void logicalReorderingKeepsOldPositionAndCreatesNewInterval() throws Exception {
        var a=upload.upload(202,MediaContext.IDENTITY_PROFILE,"202",image(205));
        long old=positionedAttach(202,a.mediaId(),0);
        long reordered=new TransactionTemplate(manager).execute(s->references.replace(202,old,a.mediaId(),MediaContext.IDENTITY_PROFILE,"202","GALLERY",2));
        assertThat(reordered).isNotEqualTo(old);
        assertThat(catalog.findReference(old).orElseThrow().position()).isZero();
        assertThat(catalog.findReference(old).orElseThrow().isCurrent()).isFalse();
        assertThat(catalog.findReference(reordered).orElseThrow().position()).isEqualTo(2);
        assertThat(catalog.findReference(reordered).orElseThrow().isCurrent()).isTrue();
        assertThat(positionedAttach(202,a.mediaId(),2)).isEqualTo(reordered);
        long unpositioned=attach(202,a.mediaId(),MediaContext.IDENTITY_PROFILE,"202","PHOTO");
        assertThat(catalog.findReference(unpositioned).orElseThrow().position()).isNull();
    }
    @Test void negativePositionAndMissingConsumerTransactionAreRejected() throws Exception {
        var a=upload.upload(203,MediaContext.IDENTITY_PROFILE,"203",image(206));
        assertThatThrownBy(()->positionedAttach(203,a.mediaId(),-1)).isInstanceOf(IllegalArgumentException.class);
        long old=positionedAttach(203,a.mediaId(),0);
        assertThatThrownBy(()->new TransactionTemplate(manager).execute(s->references.replace(203,old,a.mediaId(),MediaContext.IDENTITY_PROFILE,"203","GALLERY",-1)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(catalog.findReference(old).orElseThrow().isCurrent()).isTrue();
        assertThatThrownBy(()->references.associate(203,a.mediaId(),MediaContext.IDENTITY_PROFILE,"203","GALLERY",1))
            .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
    }
    @Test void concurrentIdenticalPositionAssociationReturnsOneReferenceAndAudit() throws Exception {
        var a=upload.upload(204,MediaContext.IDENTITY_PROFILE,"204",image(207));
        var pool=Executors.newFixedThreadPool(4);var start=new CountDownLatch(1);
        try {
            var futures=new ArrayList<Future<Long>>();
            for(int i=0;i<4;i++) futures.add(pool.submit(()->{start.await();return positionedAttach(204,a.mediaId(),1);}));
            start.countDown();var ids=new HashSet<Long>();for(var future:futures) ids.add(future.get(20,TimeUnit.SECONDS));
            assertThat(ids).hasSize(1);assertThat(catalog.findReferences(a.mediaId(),0,100)).hasSize(1);
            assertThat(catalog.findAuditEvents(a.mediaId(),0,100).stream().filter(e->e.operation()==MediaAuditOperation.REFERENCE_RECORDED)).hasSize(1);
        } finally {pool.shutdownNow();}
    }
    @Test void positionedReplacementAndAssociationRollBackTogether() throws Exception {
        var a=upload.upload(205,MediaContext.IDENTITY_PROFILE,"205",image(208));
        var b=upload.upload(205,MediaContext.IDENTITY_PROFILE,"205",image(209));
        long old=positionedAttach(205,a.mediaId(),1);int auditCount=catalog.findAuditEvents(a.mediaId(),0,100).size();
        assertThatThrownBy(()->new TransactionTemplate(manager).execute(s->{
            references.replace(205,old,b.mediaId(),MediaContext.IDENTITY_PROFILE,"205","GALLERY",1);
            references.associate(205,b.mediaId(),MediaContext.IDENTITY_PROFILE,"205","GALLERY",2);
            throw new IllegalStateException("aggregate save failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(catalog.findReference(old).orElseThrow().isCurrent()).isTrue();
        assertThat(catalog.findReference(old).orElseThrow().position()).isEqualTo(1);
        assertThat(catalog.findReferences(b.mediaId(),0,100)).isEmpty();
        assertThat(catalog.findAuditEvents(a.mediaId(),0,100)).hasSize(auditCount);
    }
    @Test void orderedReferencesDoNotShareAuthorizationThroughPhysicalDeduplication() throws Exception {
        byte[] bytes=image(210);
        var a=upload.upload(206,MediaContext.IDENTITY_PROFILE,"206",bytes);
        var b=upload.upload(207,MediaContext.IDENTITY_PROFILE,"207",bytes);
        long first=positionedAttach(206,a.mediaId(),0),second=positionedAttach(207,b.mediaId(),2);
        assertThat(blobs.findByVariant(catalog.findVariant(a.mediaId(),"MASTER").orElseThrow().variantId()))
            .isEqualTo(blobs.findByVariant(catalog.findVariant(b.mediaId(),"MASTER").orElseThrow().variantId()));
        assertThat(resolution.resolve(206,a.mediaId(),first,"AVATAR_SMALL").bytes()).isNotEmpty();
        assertThat(resolution.resolve(207,b.mediaId(),second,"AVATAR_SMALL").bytes()).isNotEmpty();
        assertThatThrownBy(()->resolution.resolve(207,a.mediaId(),first,"AVATAR_SMALL")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->positionedAttach(207,a.mediaId(),2)).isInstanceOf(AccessDeniedException.class);
    }
    void detach(long actor,long media,long ref) {
        new TransactionTemplate(manager).executeWithoutResult(s -> references.dissociate(actor,media,ref));
    }
    MediaUploadService.Uploaded attachedUpload(long actor,MediaContext context,String resource,byte[] bytes) {
        var uploaded=upload.upload(actor,context,resource,bytes);
        assertThat(uploaded.referenceId()).isNull();
        return new MediaUploadService.Uploaded(uploaded.mediaId(),attach(actor,uploaded.mediaId(),context,resource,"PHOTO"));
    }
    byte[] image(int color) throws Exception {
        var image=new BufferedImage(80,60,BufferedImage.TYPE_INT_RGB);image.setRGB(1,1,color);
        var out=new ByteArrayOutputStream();ImageIO.write(image,"png",out);return out.toByteArray();
    }
    @Test void identicalUploadsHaveIndependentIdentityAndSharePhysicalRepresentations() throws Exception {
        var a=attachedUpload(11,MediaContext.IDENTITY_PROFILE,"11",image(1));
        var b=attachedUpload(22,MediaContext.IDENTITY_PROFILE,"22",image(1));
        assertThat(a.mediaId()).isNotEqualTo(b.mediaId());
        var va=catalog.findVariant(a.mediaId(),"MASTER").orElseThrow();var vb=catalog.findVariant(b.mediaId(),"MASTER").orElseThrow();
        assertThat(blobs.findByVariant(va.variantId())).isEqualTo(blobs.findByVariant(vb.variantId()));
        assertThat(resolution.resolve(11,a.mediaId(),a.referenceId(),"AVATAR_SMALL").bytes()).isNotEmpty();
        assertThatThrownBy(() -> resolution.resolve(22,a.mediaId(),a.referenceId(),"AVATAR_SMALL")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> resolution.resolve(11,a.mediaId(),b.referenceId(),"AVATAR_SMALL")).isInstanceOf(AccessDeniedException.class);
        governance.moderate(new ModerationDecision(a.mediaId(),null,ModerationDecision.State.BLOCKED,ModerationDecision.Reason.PRIVACY,"private note",11,Instant.now()));
        assertThatThrownBy(() -> resolution.resolve(11,a.mediaId(),a.referenceId(),"AVATAR_SMALL")).isInstanceOf(AccessDeniedException.class);
        assertThat(resolution.resolve(22,b.mediaId(),b.referenceId(),"AVATAR_SMALL").bytes()).isNotEmpty();
    }
    @Test void logicalDiscardOfOneAssetDoesNotRemoveSharedBlobOrAffectOtherAsset() throws Exception {
        byte[] bytes=image(620);var a=attachedUpload(620,MediaContext.IDENTITY_PROFILE,"620",bytes);
        var b=attachedUpload(621,MediaContext.IDENTITY_PROFILE,"621",bytes);
        var va=catalog.findVariant(a.mediaId(),"MASTER").orElseThrow();
        var vb=catalog.findVariant(b.mediaId(),"MASTER").orElseThrow();
        var shared=blobs.findByVariant(va.variantId()).orElseThrow();
        assertThat(blobs.findByVariant(vb.variantId())).contains(shared);
        detach(620,a.mediaId(),a.referenceId());
        admin.discard(a.mediaId(),new MediaAuditContext(MediaActorKind.USER,620L,Instant.now(),null));
        assertThatThrownBy(() -> resolution.resolve(620,a.mediaId(),a.referenceId(),"AVATAR_SMALL")).isInstanceOf(AccessDeniedException.class);
        assertThat(blobs.read(shared)).isNotEmpty();
        assertThat(resolution.resolve(621,b.mediaId(),b.referenceId(),"AVATAR_SMALL").bytes()).isNotEmpty();
    }
    @Test void unattachedUploadHasNoActiveReferenceAndRetentionStartsAtUpload() throws Exception {
        var a=upload.upload(101,MediaContext.IDENTITY_PROFILE,"101",image(101));
        assertThat(a.referenceId()).isNull();
        assertThat(catalog.findReferences(a.mediaId(),0,100)).isEmpty();
        assertThatThrownBy(() -> resolution.resolve(101,a.mediaId(),Long.MAX_VALUE,"AVATAR_SMALL"))
            .isInstanceOf(AccessDeniedException.class);
        var master=catalog.findVariant(a.mediaId(),"MASTER").orElseThrow();
        assertThat(master.processingVersion()).isEqualTo("V1");
        assertThat(catalog.findVariant(a.mediaId(),"AVATAR_SMALL").orElseThrow().processingVersion()).isEqualTo("V2");
        var stored=blobs.findByVariant(master.variantId()).orElseThrow();
        assertThat(blobs.read(stored)).isNotEmpty();
        var asset=catalog.findAsset(a.mediaId()).orElseThrow();
        var review=admin.review(a.mediaId(),new MediaAuditContext(MediaActorKind.USER,101L,Instant.now(),null));
        assertThat(review.decision()).isEqualTo("WAITING");
        assertThat(review.unusedSince()).isEqualTo(asset.createdAt());
    }
    @Test void associationIsIdempotentAndRollsBackWithConsumerTransaction() throws Exception {
        var a=upload.upload(102,MediaContext.IDENTITY_PROFILE,"102",image(102));
        long first=attach(102,a.mediaId(),MediaContext.IDENTITY_PROFILE,"102","PHOTO");
        assertThat(attach(102,a.mediaId(),MediaContext.IDENTITY_PROFILE,"102","PHOTO")).isEqualTo(first);
        assertThat(catalog.findReferences(a.mediaId(),0,100)).hasSize(1);
        assertThatThrownBy(() -> new TransactionTemplate(manager).execute(s -> {
            references.dissociate(102,a.mediaId(),first);
            throw new IllegalStateException("consumer rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(catalog.findReference(first).orElseThrow().isCurrent()).isTrue();
        assertThatThrownBy(() -> references.associate(102,a.mediaId(),MediaContext.IDENTITY_PROFILE,"102","PHOTO"))
            .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> attach(103,a.mediaId(),MediaContext.IDENTITY_PROFILE,"103","PHOTO"))
            .isInstanceOf(AccessDeniedException.class);
    }
    @Test void replacementPreservesHistoryAndRollsBackAtomically() throws Exception {
        var a=attachedUpload(104,MediaContext.IDENTITY_PROFILE,"104",image(104));
        var b=upload.upload(104,MediaContext.IDENTITY_PROFILE,"104",image(105));
        assertThatThrownBy(() -> new TransactionTemplate(manager).execute(s -> {
            references.replace(104,a.referenceId(),b.mediaId(),MediaContext.IDENTITY_PROFILE,"104","PHOTO");
            throw new IllegalStateException("consumer save failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(catalog.findReference(a.referenceId()).orElseThrow().isCurrent()).isTrue();
        assertThat(catalog.findReferences(b.mediaId(),0,100)).isEmpty();
        long next=new TransactionTemplate(manager).execute(s -> references.replace(104,a.referenceId(),b.mediaId(),MediaContext.IDENTITY_PROFILE,"104","PHOTO"));
        var old=catalog.findReference(a.referenceId()).orElseThrow();
        assertThat(old.unlinkReasonCode()).isEqualTo("REPLACED");
        assertThat(old.unlinkedAt()).isNotNull();
        assertThat(catalog.findReference(next).orElseThrow().isCurrent()).isTrue();
        assertThat(blobs.findByVariant(catalog.findVariant(a.mediaId(),"MASTER").orElseThrow().variantId())).isPresent();
    }
    @Test void concurrentStoresCommitOneBlobAndNoPartialObject() throws Exception {
        byte[] bytes=image(2);var pool=Executors.newFixedThreadPool(4);var start=new CountDownLatch(1);
        try {
            var tasks=new ArrayList<Future<BlobCatalog.Blob>>();
            for(int i=0;i<4;i++) tasks.add(pool.submit(() -> {start.await();return blobs.store(bytes);}));
            start.countDown();var first=tasks.get(0).get(20,TimeUnit.SECONDS);
            for(var task:tasks) assertThat(task.get(20,TimeUnit.SECONDS)).isEqualTo(first);
            assertThat(jdbc.queryForObject("select count(*) from storage_blobs where sha256=?",Long.class,first.sha256())).isEqualTo(1);
            assertThat(jdbc.queryForObject("select ready from storage_blobs where sha256=?", Boolean.class, first.sha256())).isTrue();
            assertThat(blobs.read(first)).containsExactly(bytes);
            var canonical = storageProperties.local().rootDirectory().resolve(first.storageKey());
            try (var entries = Files.newDirectoryStream(canonical.getParent(), first.sha256() + ".*")) {
                assertThat(entries).containsExactly(canonical);
            }
        } finally { pool.shutdownNow(); }
    }
    @Test void logicalRollbackPreservesKnownBlobCustody() throws Exception {
        var blob=blobs.store(image(3));
        var tx=new TransactionTemplate(manager);
        assertThatThrownBy(() -> tx.execute(status -> {
            var now=Instant.now();catalog.registerAsset(MediaAsset.create(MediaOrigin.UPLOAD,MediaContext.IDENTITY_PROFILE,"33",33L,33L,MediaSubjectType.USER,33L,"PHOTO",now),new MediaAuditContext(MediaActorKind.USER,33L,now,null));
            throw new IllegalStateException("simulate logical failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("select count(*) from storage_media_assets where owner_user_id=33",Long.class)).isZero();
        assertThat(blobs.read(blob)).isNotEmpty();
        assertThat(jdbc.queryForObject("select count(*) from storage_blobs where sha256=?",Long.class,blob.sha256())).isEqualTo(1);
    }
    @Test void failedUploadRollsBackAssetVariantsReferencesAndAuditButRetainsBlob() throws Exception {
        byte[] bytes=image(77);
        var image=new MediaImageProcessor.Representation("MASTER",bytes,"image/png",80,60);
        MediaImageProcessor broken=(input,context) -> new MediaImageProcessor.Processed(BlobCatalogAdapter.digest(input),List.of(image,image));
        var service=new MediaUploadService(catalog,blobs,broken,governance,List.of(new Configuration().policy()),manager,new SimpleMeterRegistry(),admission,java.time.Clock.systemUTC());
        assertThatThrownBy(() -> service.upload(77,MediaContext.IDENTITY_PROFILE,"77",bytes)).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("select count(*) from storage_media_assets where owner_user_id=77",Long.class)).isZero();
        var hash=BlobCatalogAdapter.digest(bytes);
        assertThat(jdbc.queryForObject("select count(*) from storage_blobs where sha256=?",Long.class,hash)).isEqualTo(1);
        assertThat(physical.readVerified(hash,bytes.length)).containsExactly(bytes);
    }
    @Test void retentionHoldDiscardAndSensitiveHistoryArePersisted() throws Exception {
        var a=attachedUpload(55,MediaContext.IDENTITY_PROFILE,"55",image(5));
        Instant now=Instant.now();var audit=new MediaAuditContext(MediaActorKind.USER,55L,now,null);
        assertThatThrownBy(() -> admin.discard(a.mediaId(),audit)).isInstanceOf(IllegalArgumentException.class);
        var sensitive=catalog.recordReference(new MediaReference(null,a.mediaId(),MediaContext.IDENTIFICATION_PHOTO,"55","CARD",null,MediaOrigin.UPLOAD,now,55L,null,null,null,null),audit);
        detach(55,a.mediaId(),a.referenceId());
        now=Instant.now();catalog.endReference(sensitive.end(now,55L,"END"),new MediaAuditContext(MediaActorKind.USER,55L,now,null));
        assertThat(admin.review(a.mediaId(),new MediaAuditContext(MediaActorKind.USER,55L,now.plusSeconds(91L*86400),null)).retentionClass()).isEqualTo("SENSITIVE");
        governance.legalHold(a.mediaId(),true,"Retention fixture obligation",audit);
        assertThat(admin.review(a.mediaId(),audit).decision()).isEqualTo("LEGAL_HOLD");
        admin.discard(a.mediaId(),audit);
        assertThatThrownBy(() -> resolution.resolve(55,a.mediaId(),a.referenceId(),"AVATAR_SMALL")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> attach(55,a.mediaId(),MediaContext.IDENTITY_PROFILE,"55","PHOTO")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void backfillIsIdempotentUnknownHeldAndRollbackPreservesBytes() {
        var audit=new MediaAuditContext(MediaActorKind.SYSTEM,null,Instant.now(),null);
        long before=jdbc.queryForObject("select count(*) from storage_blobs",Long.class);
        var first=legacy.apply("images/fixture.jpg",audit);var second=legacy.apply("images/fixture.jpg",audit);
        assertThat(jdbc.queryForObject("select count(*) from storage_blobs",Long.class)).isEqualTo(before);
        assertThat(first.mediaId()).isEqualTo(second.mediaId());
        assertThat(catalog.findAsset(first.mediaId()).orElseThrow().ownerUserId()).isNull();
        assertThat(admin.review(first.mediaId(),audit).decision()).isEqualTo("LEGAL_HOLD");
        governance.legalHold(first.mediaId(),false,"Authorized fixture release",audit);
        assertThat(admin.review(first.mediaId(),audit).decision()).isEqualTo("INDETERMINATE");
        governance.legalHold(first.mediaId(),true,"Retention fixture obligation",audit);
        legacy.rollback("images/fixture.jpg",audit);
        assertThat(legacy.inspect("images/fixture.jpg").state()).isEqualTo("ROLLED_BACK");
        var variant=catalog.findVariant(first.mediaId(),"MASTER").orElseThrow();
        assertThat(variant.storageKey()).isEqualTo("images/fixture.jpg");
        assertThat(blobs.findByVariant(variant.variantId())).isEmpty();
        assertThat(BlobCatalogAdapter.digest(legacySource.read(variant.storageKey()))).isEqualTo(variant.checksum());
    }
    @Test void legacyBackfillDetectsChangedSourceWithoutRewritingTheCheckpoint() {
        var audit=new MediaAuditContext(MediaActorKind.SYSTEM,null,Instant.now(),null);
        String key="images/changed-fixture.jpg";var first=legacy.apply(key,audit);
        legacySource.changes.put(key,new byte[]{8,9,10});
        assertThat(legacy.inspect(key).state()).isEqualTo("SOURCE_CHANGED");
        assertThatThrownBy(() -> legacy.apply(key,audit)).isInstanceOf(IllegalStateException.class);
        assertThat(legacy.inspect(key).mediaId()).isEqualTo(first.mediaId());
    }
    @Test void backfillConfirmsPresenceAndResolvesOnlyAuthorizedReference() throws Exception {
        var audit=new MediaAuditContext(MediaActorKind.SYSTEM,null,Instant.now(),null);
        String key="images/physical-regression.jpg";
        legacySource.changes.put(key,image(111));
        var result=legacy.apply(key,audit);
        var asset=catalog.findAsset(result.mediaId()).orElseThrow();
        assertThat(asset.physicalState()).isEqualTo(MediaPhysicalState.PRESENT);
        assertThat(asset.ownerUserId()).isNull();
        var now=Instant.now();
        var ref=catalog.recordReference(new MediaReference(null,result.mediaId(),MediaContext.IDENTITY_PROFILE,"111","PHOTO",null,MediaOrigin.LEGACY_IMPORT,now,null,null,null,null,null),
            new MediaAuditContext(MediaActorKind.SYSTEM,null,now,null));
        int reads=legacySource.reads.get();
        assertThatThrownBy(() -> resolution.resolve(111,result.mediaId(),ref.referenceId(),"MASTER")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> resolution.resolve(112,result.mediaId(),ref.referenceId(),"MASTER")).isInstanceOf(AccessDeniedException.class);
        assertThat(legacySource.reads.get()).isEqualTo(reads);
        assertThat(legacy.apply(key,new MediaAuditContext(MediaActorKind.SYSTEM,null,Instant.now(),null)).mediaId()).isEqualTo(result.mediaId());
    }
    @Test void unknownOrCorruptLegacyContentCannotBecomePresent() {
        var result=legacy.apply("images/not-an-image.jpg",systemAudit());
        assertThat(catalog.findAsset(result.mediaId()).orElseThrow().physicalState()).isEqualTo(MediaPhysicalState.UNKNOWN);
        String missing="images/absent-regression.jpg";legacySource.missing.add(missing);
        assertThatThrownBy(()->legacy.apply(missing,systemAudit())).isInstanceOf(com.jeepclub.backend.shared.storage.exception.StorageObjectNotFoundException.class);
    }
    MediaAuditContext systemAudit() {return new MediaAuditContext(MediaActorKind.SYSTEM,null,Instant.now(),null);}
    @Test void realBackfillFilesystemAndAuthorizedHttpGetPreserveLegacyFile(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        String key="images/2026/11/12/550e8400-e29b-41d4-a716-446655440001.png";byte[] bytes=image(114);
        var file=root.resolve(key);Files.createDirectories(file.getParent());Files.write(file,bytes);
        var modified=Files.getLastModifiedTime(file);
        var properties=new StorageProperties();properties.local().setRootDirectory(root);
        var source=new com.jeepclub.backend.storage.infra.blob.LegacyMediaSourceAdapter(
            new com.jeepclub.backend.platform.storage.local.LocalFileStorage(properties,java.time.Clock.systemUTC()));
        var importer=new LegacyBackfillAdapter(quotaEntityManager,blobs,source,catalog,governance,admin,manager,true);
        long id=importer.apply(key,systemAudit()).mediaId();
        assertThat(catalog.findAsset(id).orElseThrow().physicalState()).isEqualTo(MediaPhysicalState.PRESENT);
        var audit=systemAudit();var ref=catalog.recordReference(new MediaReference(null,id,MediaContext.IDENTITY_PROFILE,"114","PHOTO",null,
            MediaOrigin.LEGACY_IMPORT,audit.occurredAt(),null,null,null,null,null),audit);
        var resolver=new MediaResolutionService(catalog,blobs,governance,List.of(new Configuration().policy()),source);
        var controller=new com.jeepclub.backend.storage.api.http.StorageMediaController(upload,resolver,references);
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new com.jeepclub.backend.storage.api.http.StorageMediaErrors(new com.jeepclub.backend.platform.web.exception.ApiProblemFactory(new org.springframework.context.support.StaticMessageSource(),java.time.Clock.systemUTC())))
            .setCustomArgumentResolvers(new org.springframework.web.method.support.HandlerMethodArgumentResolver() {
                public boolean supportsParameter(org.springframework.core.MethodParameter p) {return p.getParameterType()==com.jeepclub.backend.platform.security.principal.UserPrincipal.class;}
                public Object resolveArgument(org.springframework.core.MethodParameter p,org.springframework.web.method.support.ModelAndViewContainer m,
                    org.springframework.web.context.request.NativeWebRequest r,org.springframework.web.bind.support.WebDataBinderFactory b) {
                    return new com.jeepclub.backend.platform.security.principal.UserPrincipal(114L,1L,null,Instant.now().plusSeconds(60));
                }
            }).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/storage/media/"+id+"/references/"+ref.referenceId()+"/variants/MASTER"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        assertThat(Files.readAllBytes(file)).containsExactly(bytes);assertThat(Files.getLastModifiedTime(file)).isEqualTo(modified);
        assertThat(importer.apply(key,systemAudit()).mediaId()).isEqualTo(id);
    }
    MediaAsset physicalCandidate(String key,byte[] bytes) {
        var result=legacy.apply(key,systemAudit());
        return catalog.findAsset(result.mediaId()).orElseThrow();
    }
    @Test void physicalConfirmationChecksDigestVersionAndAuditAtomicity() {
        var asset=physicalCandidate("images/proof-audit.jpg",new byte[]{1});
        var variant=catalog.findVariant(asset.mediaId(),"MASTER").orElseThrow();
        byte[] proof=legacySource.read(variant.storageKey());
        assertThatThrownBy(()->catalog.confirmPhysicalPresence(asset.mediaId(),asset.version(),variant.variantId(),new byte[]{1},systemAudit())).isInstanceOf(IllegalArgumentException.class);
        assertThat(catalog.findAsset(asset.mediaId()).orElseThrow().physicalState()).isEqualTo(MediaPhysicalState.UNKNOWN);
        String constraint="ck_r61_physical_audit_failure";
        jdbc.execute("alter table storage_governance_events add constraint "+constraint+" check (media_id <> "+asset.mediaId()+" or operation <> 'PHYSICAL_PRESENCE_CONFIRMED')");
        try {
            assertThatThrownBy(()->catalog.confirmPhysicalPresence(asset.mediaId(),asset.version(),variant.variantId(),proof,systemAudit())).isInstanceOf(RuntimeException.class);
            assertThat(catalog.findAsset(asset.mediaId()).orElseThrow()).isEqualTo(asset);
            assertThat(catalog.findAuditEvents(asset.mediaId(),0,100)).noneMatch(e->e.operation()==MediaAuditOperation.ASSET_METADATA_UPDATED);
        } finally {
            boolean mysql=jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->c.getMetaData().getDatabaseProductName().contains("MySQL"));
            jdbc.execute("alter table storage_governance_events drop "+(mysql?"check ":"constraint ")+constraint);
        }
        var confirmed=catalog.confirmPhysicalPresence(asset.mediaId(),asset.version(),variant.variantId(),proof,systemAudit());
        assertThat(confirmed.physicalState()).isEqualTo(MediaPhysicalState.PRESENT);
        assertThat(confirmed.version()).isEqualTo(asset.version()+1);
        assertThatThrownBy(()->catalog.confirmPhysicalPresence(asset.mediaId(),asset.version(),variant.variantId(),proof,systemAudit())).isInstanceOf(jakarta.persistence.OptimisticLockException.class);
    }
    @Test void concurrentPhysicalConfirmationsHaveOneVersionedWinner() throws Exception {
        var asset=physicalCandidate("images/proof-concurrent.jpg",new byte[]{1});
        var variant=catalog.findVariant(asset.mediaId(),"MASTER").orElseThrow();byte[] proof=legacySource.read(variant.storageKey());
        var pool=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);
        try {
            var futures=new ArrayList<Future<Boolean>>();
            for(int i=0;i<2;i++) futures.add(pool.submit(()->{start.await();try {
                catalog.confirmPhysicalPresence(asset.mediaId(),asset.version(),variant.variantId(),proof,systemAudit());return true;
            } catch(org.springframework.orm.ObjectOptimisticLockingFailureException | jakarta.persistence.OptimisticLockException conflict) {return false;}}));
            start.countDown();int winners=0;for(var future:futures) if(future.get(20,TimeUnit.SECONDS)) winners++;
            assertThat(winners).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from storage_governance_events where media_id=? and operation='PHYSICAL_PRESENCE_CONFIRMED'",Long.class,asset.mediaId())).isEqualTo(1);
        } finally {pool.shutdownNow();}
    }
    @Test void verifiedBackfillReapplicationPreservesModerationHoldAndIdentity() throws Exception {
        String key="images/proof-reapply.jpg";legacySource.changes.put(key,image(113));
        long id=legacy.apply(key,systemAudit()).mediaId();
        governance.moderate(new ModerationDecision(id,null,ModerationDecision.State.BLOCKED,ModerationDecision.Reason.PRIVACY,"fixture",113,Instant.now()));
        legacy.rollback(key,systemAudit());
        assertThat(legacy.apply(key,systemAudit()).mediaId()).isEqualTo(id);
        assertThat(catalog.findAsset(id).orElseThrow().physicalState()).isEqualTo(MediaPhysicalState.PRESENT);
        assertThat(admin.list(0,100,MediaContext.UNKNOWN,"BLOCKED")).extracting(MediaAdministration.Entry::mediaId).contains(id);
        assertThat(admin.review(id,systemAudit()).decision()).isEqualTo("LEGAL_HOLD");
        assertThat(jdbc.queryForObject("select count(*) from storage_media_variants where media_id=?",Long.class,id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from storage_legacy_checkpoints where media_id=?",Long.class,id)).isEqualTo(1);
    }
    @Test void referenceModerationDoesNotHideAnotherReferenceAndCanBeRestored() throws Exception {
        var a=attachedUpload(66,MediaContext.IDENTITY_PROFILE,"66",image(6));
        long second=attach(66,a.mediaId(),MediaContext.IDENTITY_PROFILE,"66","GALLERY");
        governance.moderate(new ModerationDecision(a.mediaId(),a.referenceId(),ModerationDecision.State.HIDDEN,ModerationDecision.Reason.PRIVACY,"internal",66,Instant.now()));
        assertThatThrownBy(() -> resolution.resolve(66,a.mediaId(),a.referenceId(),"AVATAR_SMALL")).isInstanceOf(AccessDeniedException.class);
        assertThat(resolution.resolve(66,a.mediaId(),second,"AVATAR_SMALL").bytes()).isNotEmpty();
        governance.moderate(new ModerationDecision(a.mediaId(),a.referenceId(),ModerationDecision.State.VISIBLE,ModerationDecision.Reason.RESTORED,null,66,Instant.now()));
        assertThat(resolution.resolve(66,a.mediaId(),a.referenceId(),"AVATAR_SMALL").bytes()).isNotEmpty();
    }
    @Test void contextualBlockSurvivesReassociationUntilAuthorizedRestoration() throws Exception {
        var a=attachedUpload(91,MediaContext.IDENTITY_PROFILE,"91",image(91));
        governance.moderate(new ModerationDecision(a.mediaId(),a.referenceId(),ModerationDecision.State.BLOCKED,ModerationDecision.Reason.PRIVACY,"scope",91,Instant.now()));
        detach(91,a.mediaId(),a.referenceId());
        long second=attach(91,a.mediaId(),MediaContext.IDENTITY_PROFILE,"91","PHOTO");
        assertThatThrownBy(() -> resolution.resolve(91,a.mediaId(),second,"AVATAR_SMALL")).isInstanceOf(AccessDeniedException.class);
        long separate=attach(91,a.mediaId(),MediaContext.IDENTITY_PROFILE,"91","GALLERY");
        assertThat(resolution.resolve(91,a.mediaId(),separate,"AVATAR_SMALL").bytes()).isNotEmpty();
        governance.moderate(new ModerationDecision(a.mediaId(),a.referenceId(),ModerationDecision.State.VISIBLE,ModerationDecision.Reason.RESTORED,null,91,Instant.now()));
        assertThat(resolution.resolve(91,a.mediaId(),second,"AVATAR_SMALL").bytes()).isNotEmpty();
    }
    @Test void moderationCannotResurrectDiscardedMedia() throws Exception {
        var a=attachedUpload(92,MediaContext.IDENTITY_PROFILE,"92",image(92));detach(92,a.mediaId(),a.referenceId());
        admin.discard(a.mediaId(),new MediaAuditContext(MediaActorKind.USER,92L,Instant.now(),null));
        for(var state:List.of(ModerationDecision.State.VISIBLE,ModerationDecision.State.HIDDEN,ModerationDecision.State.BLOCKED)) {
            assertThatThrownBy(() -> governance.moderate(new ModerationDecision(a.mediaId(),null,state,state==ModerationDecision.State.VISIBLE?ModerationDecision.Reason.RESTORED:ModerationDecision.Reason.PRIVACY,null,92,Instant.now()))).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> resolution.resolve(92,a.mediaId(),a.referenceId(),"AVATAR_SMALL")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> attach(92,a.mediaId(),MediaContext.IDENTITY_PROFILE,"92","PHOTO")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void backfillReappliesSameAssetAfterRollbackAndRejectsChangedSource() throws Exception {
        var audit=new MediaAuditContext(MediaActorKind.SYSTEM,null,Instant.now(),null);String key="images/reapply.jpg";
        var first=legacy.apply(key,audit);legacy.rollback(key,audit);
        var pool=Executors.newFixedThreadPool(2);
        try {
            var a=pool.submit(() -> legacy.apply(key,audit));var b=pool.submit(() -> legacy.apply(key,audit));
            assertThat(a.get(20,TimeUnit.SECONDS).mediaId()).isEqualTo(first.mediaId());
            assertThat(b.get(20,TimeUnit.SECONDS).state()).isEqualTo("CATALOGUED");
        } finally {pool.shutdownNow();}
        assertThat(admin.review(first.mediaId(),audit).decision()).isEqualTo("LEGAL_HOLD");
        legacy.rollback(key,audit);legacySource.changes.put(key,new byte[]{91,92,93});
        assertThatThrownBy(() -> legacy.apply(key,audit)).isInstanceOf(IllegalStateException.class);
        assertThat(legacy.inspect(key).state()).isEqualTo("ROLLED_BACK");
    }
    @Test void holdRequiresPrivateJustificationForBothTransitions() throws Exception {
        var a=attachedUpload(93,MediaContext.IDENTITY_PROFILE,"93",image(93));var audit=new MediaAuditContext(MediaActorKind.USER,93L,Instant.now(),null);
        assertThatThrownBy(() -> governance.legalHold(a.mediaId(),true," ",audit)).isInstanceOf(IllegalArgumentException.class);
        governance.legalHold(a.mediaId(),true,"Private retention justification",audit);
        assertThatThrownBy(() -> governance.legalHold(a.mediaId(),false,null,audit)).isInstanceOf(IllegalArgumentException.class);
        assertThat(admin.review(a.mediaId(),audit).decision()).isEqualTo("LEGAL_HOLD");
        governance.legalHold(a.mediaId(),false,"Private release justification",audit);
        assertThat(jdbc.queryForObject("select internal_note from storage_governance_events where media_id=? and operation='LEGAL_HOLD_RELEASED'",String.class,a.mediaId())).isEqualTo("Private release justification");
        assertThat(admin.events(a.mediaId(),0,100).toString()).doesNotContain("Private release justification");
    }
    @Test void missingUserBudgetWithHistoricalPermitsFailsClosed() {
        long actor=987781L;
        var prior=admission.reserve(actor);admission.charge(prior,1000);admission.finish(prior);
        assertThat(jdbc.update("delete from storage_upload_budgets where scope_id=?",actor)).isEqualTo(1);
        assertThatThrownBy(() -> admission.reserve(actor)).isInstanceOf(IllegalStateException.class)
            .hasMessage("Upload budget requires reconciliation");
        assertThat(jdbc.queryForObject("select count(*) from storage_upload_budgets where scope_id=?",Long.class,actor)).isZero();
        assertThat(jdbc.queryForObject("select accounted_bytes from storage_upload_permits where id=?",Long.class,prior.id())).isEqualTo(1000);
    }
    @Test void uploadAdmissionSerializesPerUserConcurrencyAndRetainsCustodyCharges() {
        var a=admission.reserve(94);var b=admission.reserve(94);
        assertThatThrownBy(() -> admission.reserve(94)).isInstanceOf(UploadAdmission.LimitExceeded.class);
        admission.finish(a);var c=admission.reserve(94);admission.charge(c,1000);admission.finish(c);admission.finish(c);admission.finish(b);
        assertThat(jdbc.queryForObject("select used_bytes from storage_upload_budgets where scope_id=94",Long.class)).isEqualTo(1000);
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=94",Integer.class)).isZero();
    }
    @Test void hourlyAndLifetimeLimitsRejectBeforeProcessingOrStorage() {
        var limited=new SqlUploadAdmission(emForQuota(),manager,64L*1024*1024,100L*1024*1024,1,1,10);
        var permit=limited.reserve(95);limited.finish(permit);
        assertThatThrownBy(() -> limited.reserve(95)).isInstanceOf(UploadAdmission.LimitExceeded.class);
    }
    @Test void byteAndRetainedUploadBudgetsRemainIndependentOfHourlyAllowance() {
        var byteLimited=new SqlUploadAdmission(emForQuota(),manager,20L*1024*1024,100L*1024*1024,30,2,10);
        var pending=byteLimited.reserve(96);assertThatThrownBy(() -> byteLimited.reserve(96)).isInstanceOf(UploadAdmission.LimitExceeded.class);byteLimited.finish(pending);
        var retained=new SqlUploadAdmission(emForQuota(),manager,64L*1024*1024,100L*1024*1024,30,2,1);
        var charged=retained.reserve(97);retained.charge(charged,1000);retained.finish(charged);
        assertThatThrownBy(() -> retained.reserve(97)).isInstanceOf(UploadAdmission.LimitExceeded.class);
    }
    @Autowired jakarta.persistence.EntityManager quotaEntityManager;
    private jakarta.persistence.EntityManager emForQuota() {return quotaEntityManager;}
    @Test void reconciliationBatchesSqlRegardlessOfPageSize() {
        var stats=quotaEntityManager.getEntityManagerFactory().unwrap(org.hibernate.SessionFactory.class).getStatistics();boolean previous=stats.isStatisticsEnabled();stats.setStatisticsEnabled(true);
        try {
            for(int i=1;i<=12;i++) blobs.store(new byte[]{(byte)(100+i)});
            stats.clear();inspection.inspect("",1);long small=stats.getPrepareStatementCount();
            stats.clear();inspection.inspect("",12);long large=stats.getPrepareStatementCount();
            assertThat(small).isBetween(1L,3L);assertThat(large).isLessThanOrEqualTo(small);
            var fs=inspection.inspect("",2,null,true);assertThat(fs.uncataloguedFiles()).hasSizeLessThanOrEqualTo(2);
        } finally {stats.setStatisticsEnabled(previous);}
    }
    @Test void admissionRejectsBeforeReadingTheUploadPayload() {
        var a=admission.reserve(98);var b=admission.reserve(98);
        try {assertThatThrownBy(() -> upload.upload(98,MediaContext.IDENTITY_PROFILE,"98",() -> {throw new AssertionError("Payload read before admission");})).isInstanceOf(UploadAdmission.LimitExceeded.class);}
        finally {admission.finish(a);admission.finish(b);}
    }
    @Test void publishedWave3CopiedCheckpointIsReappliedWithoutCreatingAnotherAssetOrCopy() throws Exception {
        String key="images/wave3-copy.jpg";byte[] bytes=image(115);legacySource.changes.put(key,bytes);var blob=blobs.store(bytes);
        var audit=new MediaAuditContext(MediaActorKind.SYSTEM,null,Instant.now(),null);
        long id=new TransactionTemplate(manager).execute(status -> {
            String sourceId=BlobCatalogAdapter.digest(("LOCAL\0"+key).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var asset=catalog.registerAsset(MediaAsset.create(MediaOrigin.LEGACY_IMPORT,MediaContext.UNKNOWN,sourceId,null,null,MediaSubjectType.UNKNOWN,null,"LEGACY_CUSTODY",audit.occurredAt()),audit);
            var variant=catalog.registerVariant(new MediaVariant(null,asset.mediaId(),"MASTER",MediaVariantRole.MASTER,"LOCAL","storage-blobs",blob.storageKey(),"application/octet-stream",bytes.length,null,null,"SHA-256",blob.sha256(),null,"LEGACY_V1",null,audit.occurredAt()),audit);
            blobs.bind(variant.variantId(),blob);governance.initialize(asset.mediaId(),blob.sha256(),true,audit);
            governance.legalHold(asset.mediaId(),true,"Published legacy custody",audit);
            var checkpoint=new com.jeepclub.backend.storage.infra.persistence.entity.LegacyMediaCheckpointEntity();checkpoint.setSourceId(sourceId);checkpoint.setLegacyKey(key);checkpoint.setMediaId(asset.mediaId());quotaEntityManager.persist(checkpoint);
            return asset.mediaId();
        });
        legacy.rollback(key,audit);assertThat(legacy.apply(key,audit).mediaId()).isEqualTo(id);
        assertThat(catalog.findAsset(id).orElseThrow().physicalState()).isEqualTo(MediaPhysicalState.PRESENT);
        assertThat(catalog.findVariant(id,"MASTER").orElseThrow().storageKey()).isEqualTo(blob.storageKey());
        assertThat(jdbc.queryForObject("select count(*) from storage_media_variants where media_id=?",Long.class,id)).isEqualTo(1);
        assertThat(blobs.read(blob)).containsExactly(bytes);
    }
    @Test void reapplyingCheckpointDoesNotUndoIndependentLogicalDiscard() throws Exception {
        String key="images/independently-discarded.jpg";legacySource.changes.put(key,image(116));
        long id=legacy.apply(key,systemAudit()).mediaId();admin.discard(id,systemAudit());
        assertThat(legacy.apply(key,systemAudit()).mediaId()).isEqualTo(id);
        assertThat(admin.list(0,100,MediaContext.UNKNOWN,"DISCARDED")).extracting(MediaAdministration.Entry::mediaId).contains(id);
        var now=systemAudit();
        assertThatThrownBy(()->catalog.recordReference(new MediaReference(null,id,MediaContext.IDENTITY_PROFILE,"116","PHOTO",null,
            MediaOrigin.LEGACY_IMPORT,now.occurredAt(),null,null,null,null,null),now)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void realLegacySourcePersistsVerifiedMimeAndDimensionsWithoutCopy() throws Exception {
        String key="images/2026/11/09/550e8400-e29b-41d4-a716-446655440000.jpg";byte[] bytes=image(99);
        var provider=org.mockito.Mockito.mock(com.jeepclub.backend.shared.storage.FileStorage.class);
        org.mockito.Mockito.when(provider.load(key)).thenReturn(new com.jeepclub.backend.shared.storage.StorageResource(key,bytes));
        var source=new com.jeepclub.backend.storage.infra.blob.LegacyMediaSourceAdapter(provider);
        var importer=new LegacyBackfillAdapter(quotaEntityManager,blobs,source,catalog,governance,admin,manager,true);
        long before=jdbc.queryForObject("select count(*) from storage_blobs",Long.class);
        var result=importer.apply(key,new MediaAuditContext(MediaActorKind.SYSTEM,null,Instant.now(),null));
        var variant=catalog.findVariant(result.mediaId(),"MASTER").orElseThrow();
        assertThat(variant.storageKey()).isEqualTo(key);assertThat(variant.mimeType()).isEqualTo("image/png");
        assertThat(variant.width()).isEqualTo(80);assertThat(variant.height()).isEqualTo(60);
        assertThat(jdbc.queryForObject("select count(*) from storage_blobs",Long.class)).isEqualTo(before);
        org.mockito.Mockito.verify(provider).load(key);org.mockito.Mockito.verifyNoMoreInteractions(provider);
    }
    @Test void concurrentUploadAdmissionNeverExceedsTheSharedUserLimit() throws Exception {
        var warmup=admission.reserve(99);admission.finish(warmup);
        var pool=Executors.newFixedThreadPool(4);var start=new CountDownLatch(1);var granted=new ArrayList<UploadAdmission.Permit>();
        try {
            var futures=new ArrayList<Future<UploadAdmission.Permit>>();
            for(int i=0;i<4;i++) futures.add(pool.submit(() -> {start.await();try{return admission.reserve(99);}catch(UploadAdmission.LimitExceeded denied){return null;}}));
            start.countDown();for(var future:futures){var permit=future.get(20,TimeUnit.SECONDS);if(permit!=null) granted.add(permit);}
            assertThat(granted).hasSize(2);
            assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=99",Integer.class)).isEqualTo(2);
        } finally {for(var permit:granted) admission.finish(permit);pool.shutdownNow();}
        assertThat(jdbc.queryForObject("select in_flight from storage_upload_budgets where scope_id=99",Integer.class)).isZero();
    }
    @Test void historicalReferenceIsDeniedEvenWhenConsumerAuthorizesIt() throws Exception {
        var a=attachedUpload(44,MediaContext.IDENTITY_PROFILE,"44",image(4));
        long active=attach(44,a.mediaId(),MediaContext.IDENTITY_PROFILE,"44","OTHER");
        var now=Instant.now();catalog.endReference(catalog.findReference(a.referenceId()).orElseThrow().end(now,44L,"REPLACED"),new MediaAuditContext(MediaActorKind.USER,44L,now,null));
        assertThatThrownBy(() -> resolution.resolve(44,a.mediaId(),a.referenceId(),"AVATAR_SMALL")).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThat(resolution.resolve(44,a.mediaId(),active,"AVATAR_SMALL").bytes()).isNotEmpty();
        var historical=catalog.findReference(a.referenceId()).orElseThrow();
        assertThat(historical.isCurrent()).isFalse();
        assertThat(historical.unlinkReasonCode()).isEqualTo("REPLACED");
    }
}
