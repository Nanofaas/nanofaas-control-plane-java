package it.unimib.datai.nanofaas.modules.containerddeploymentprovider.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "it.unimib.datai.nanofaas.modules.containerddeploymentprovider..",
        importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule DOES_NOT_DEPEND_ON_OTHER_MODULES =
            noClasses()
                    .that().resideInAPackage("..modules.containerddeploymentprovider..")
                    .should().dependOnClassesThat(
                            resideInAPackage("..modules..")
                                    .and(DescribedPredicate.not(resideInAPackage(
                                            "..modules.containerddeploymentprovider.."))))
                    .as("module must not depend on other modules (SPI isolation)");

    @ArchTest
    static final ArchRule DOES_NOT_DEPEND_ON_CORE_IMPLEMENTATIONS =
            noClasses()
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("it.unimib.datai.nanofaas.controlplane..", "it.unimib.datai.nanofaas.execution..",
                            "it.unimib.datai.nanofaas.scheduler..")
                    .as("a module consumes contracts and ports, never core implementations");
}
