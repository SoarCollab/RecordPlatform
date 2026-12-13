package cn.flying.architecture;

import cn.flying.BackendWebApplication;
import cn.flying.common.lock.DistributedLock;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;
import org.apache.dubbo.config.annotation.DubboReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Set;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * ArchUnit and Spring Modulith structural guards for {@code platform-backend}.
 */
class BackendArchitectureTest {

    private static final JavaClasses BACKEND_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("cn.flying");

    /**
     * Approved DB-lease-protected or instance-local @Scheduled methods exempt from Redisson @DistributedLock.
     */
    private static final Set<String> APPROVED_NON_LOCKED_SCHEDULED_METHODS = Set.of(
            "cn.flying.service.outbox.OutboxPublisher.publishPendingEvents()",
            "cn.flying.service.manifest.backfill.ManifestBackfillRunService.processPlannedRuns()",
            "cn.flying.service.manifest.backfill.ManifestReferenceSweepService.sweepDueMarks()",
            "cn.flying.service.sse.SseEmitterManager.sendHeartbeat()",
            "cn.flying.service.monitor.SagaMetricsScheduler.refreshMetrics()",
            "cn.flying.service.monitor.StorageCapacityMetricsBinder.refreshStorageNodeMetrics()",
            // Delegates locking directly to IntegrityCheckService#executeWithLock (canonical integrity-check-lock)
            "cn.flying.service.integrity.IntegrityCheckScheduler.runScheduledCheck()"
    );

    @Test
    void controllersMustNotDependDirectlyOnDaoMappers() {
        ArchRule rule = noClasses()
                .that().resideInAPackage("cn.flying.controller..")
                .should().dependOnClassesThat().resideInAPackage("cn.flying.dao.mapper..");
        rule.check(BACKEND_CLASSES);
    }

    @Test
    void securityAndStorageServiceSubdomainsShouldBeFreeOfCycles() {
        JavaClasses subdomainClasses = BACKEND_CLASSES.that(
                com.tngtech.archunit.base.DescribedPredicate.describe(
                        "in security/storage service subdomains",
                        javaClass -> {
                            String pkg = javaClass.getPackageName();
                            return pkg.startsWith("cn.flying.service.key")
                                    || pkg.startsWith("cn.flying.service.manifest")
                                    || pkg.startsWith("cn.flying.service.attestation")
                                    || pkg.startsWith("cn.flying.service.proof")
                                    || pkg.startsWith("cn.flying.service.upload")
                                    || pkg.startsWith("cn.flying.service.file")
                                    || pkg.startsWith("cn.flying.service.crypto");
                        }));
        assertThat(subdomainClasses).isNotEmpty();
        ArchRule rule = SlicesRuleDefinition.slices()
                .matching("cn.flying.service.(*)..")
                .should().beFreeOfCycles()
                .allowEmptyShould(false);
        rule.check(subdomainClasses);
    }

    @Test
    void springModulithShouldDetectTopLevelModulesWithoutError() {
        ApplicationModules modules = ApplicationModules.of(BackendWebApplication.class);
        assertThat(modules.stream()).isNotEmpty();
    }

    @Test
    void scheduledMethodsMustDeclareDistributedLockOrBeExplicitlyApproved() {
        ArchRule rule = methods()
                .that().areAnnotatedWith(Scheduled.class)
                .should(new ArchCondition<>("be annotated with @DistributedLock or be explicitly approved") {
                    @Override
                    public void check(JavaMethod method, ConditionEvents events) {
                        String signature = method.getFullName();
                        if (method.isAnnotatedWith(DistributedLock.class)
                                || APPROVED_NON_LOCKED_SCHEDULED_METHODS.contains(signature)) {
                            return;
                        }
                        events.add(SimpleConditionEvent.violated(
                                method,
                                signature + " declares @Scheduled without @DistributedLock or whitelist approval"));
                    }
                });
        rule.check(BACKEND_CLASSES);
    }

    @Test
    void dubboReferencesMustStayInsideRemotePackage() {
        ArchRule rule = fields()
                .that().areAnnotatedWith(DubboReference.class)
                .should().beDeclaredInClassesThat().resideInAPackage("cn.flying.service.remote..");
        rule.check(BACKEND_CLASSES);
    }

    @Test
    void refactoredPackagesMustNotUseAutowiredOrSynchronized() {
        ArchRule noAutowired = noFields()
                .that().areDeclaredInClassesThat().resideInAnyPackage(
                        "cn.flying.service.upload..",
                        "cn.flying.service.file..",
                        "cn.flying.service.crypto..")
                .should().beAnnotatedWith(Autowired.class);
        ArchRule noSynchronized = noMethods()
                .that().areDeclaredInClassesThat().resideInAnyPackage(
                        "cn.flying.service.upload..",
                        "cn.flying.service.file..",
                        "cn.flying.service.crypto..")
                .should().haveModifier(JavaModifier.SYNCHRONIZED);

        noAutowired.check(BACKEND_CLASSES);
        noSynchronized.check(BACKEND_CLASSES);
    }
}
