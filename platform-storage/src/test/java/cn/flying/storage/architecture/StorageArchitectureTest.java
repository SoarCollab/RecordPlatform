package cn.flying.storage.architecture;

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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Set;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

/**
 * ArchUnit structural guards for {@code platform-storage}.
 */
class StorageArchitectureTest {

    private static final JavaClasses STORAGE_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("cn.flying.storage");

    private static final Set<String> CLUSTER_LOCKED_SCHEDULED_METHODS = Set.of(
            "cn.flying.storage.service.ConsistencyRepairService.scheduledRepair()",
            "cn.flying.storage.service.StandbyPoolManager.checkDomainHealthAndPromote()",
            "cn.flying.storage.service.DomainRecoveryListener.checkPendingSyncs()"
    );

    private static final Set<String> LEASE_OR_LOCAL_PROBE_SCHEDULED_METHODS = Set.of(
            "cn.flying.storage.service.DirectUploadStagingCleanupService.cleanupExpiredStagingObjects()",
            "cn.flying.storage.core.S3Monitor.scheduledCheckNodes()"
    );

    @Test
    void storageSubpackagesShouldBeFreeOfCycles() {
        ArchRule rule = SlicesRuleDefinition.slices()
                .matching("cn.flying.storage.(*)..")
                .should().beFreeOfCycles();
        rule.check(STORAGE_CLASSES);
    }

    @Test
    void scheduledMethodsMustBeClusterLockedOrApprovedProbe() {
        ArchRule rule = methods()
                .that().areAnnotatedWith(Scheduled.class)
                .should(new ArchCondition<>("be cluster-locked, leased, or an approved local probe") {
                    @Override
                    public void check(JavaMethod method, ConditionEvents events) {
                        String signature = method.getFullName();
                        if (CLUSTER_LOCKED_SCHEDULED_METHODS.contains(signature)) {
                            boolean usesRLock = method.getOwner().getFieldAccessesFromSelf().stream()
                                    .anyMatch(access -> access.getTarget().getRawType()
                                            .getName().contains("RedissonClient"))
                                    || method.getMethodCallsFromSelf().stream()
                                    .anyMatch(call -> call.getTargetOwner().getName().contains("RLock")
                                            || call.getTargetOwner().getName().contains("RedissonClient"));
                            if (!usesRLock) {
                                events.add(SimpleConditionEvent.violated(
                                        method,
                                        signature + " is registered as cluster-locked but does not use Redisson RLock"));
                            }
                            return;
                        }
                        if (!LEASE_OR_LOCAL_PROBE_SCHEDULED_METHODS.contains(signature)) {
                            events.add(SimpleConditionEvent.violated(
                                    method,
                                    signature + " is an unguarded @Scheduled method in platform-storage"));
                        }
                    }
                });
        rule.check(STORAGE_CLASSES);
    }

    @Test
    void refactoredCollaboratorsMustNotUseAutowiredOrSynchronized() {
        String[] refactoredClasses = {
                "cn.flying.storage.service.StorageReadRouter",
                "cn.flying.storage.service.DirectUploadOrchestrator",
                "cn.flying.storage.service.SameEndpointCopier",
                "cn.flying.storage.service.CrossEndpointStreamer",
                "cn.flying.storage.service.StorageClusterAdminService"
        };
        ArchRule noAutowired = noFields()
                .that().areDeclaredInClassesThat().haveNameMatching(
                        "cn\\.flying\\.storage\\.service\\.(StorageReadRouter|DirectUploadOrchestrator|SameEndpointCopier|CrossEndpointStreamer|StorageClusterAdminService)")
                .should().beAnnotatedWith(Autowired.class);
        ArchRule noSynchronized = noMethods()
                .that().areDeclaredInClassesThat().haveNameMatching(
                        "cn\\.flying\\.storage\\.service\\.(StorageReadRouter|DirectUploadOrchestrator|SameEndpointCopier|CrossEndpointStreamer|StorageClusterAdminService)")
                .should().haveModifier(JavaModifier.SYNCHRONIZED);
        ArchRule allPresent = classes()
                .that().haveFullyQualifiedName(refactoredClasses[0])
                .or().haveFullyQualifiedName(refactoredClasses[1])
                .or().haveFullyQualifiedName(refactoredClasses[2])
                .or().haveFullyQualifiedName(refactoredClasses[3])
                .or().haveFullyQualifiedName(refactoredClasses[4])
                .should().bePublic();

        allPresent.check(STORAGE_CLASSES);
        noAutowired.check(STORAGE_CLASSES);
        noSynchronized.check(STORAGE_CLASSES);
    }
}
