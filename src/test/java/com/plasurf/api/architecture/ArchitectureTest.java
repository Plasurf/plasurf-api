package com.plasurf.api.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * 모듈 하나로 두는 대신 패키지 경계를 이 테스트로 지킨다.
 *
 * 주의: 아직 코드가 없는 패키지가 많아서 allowEmptyShould(true)를 둔다.
 * 빼면 대상 클래스가 하나도 없는 규칙이 실패한다.
 */
@AnalyzeClasses(packages = "com.plasurf.api", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String[] DOMAINS = {
        "..auth..", "..profile..", "..place..", "..record..", "..post..",
        "..feed..", "..social..", "..report..", "..media.."
    };

    /** media-processor는 HTTP 요청 처리와 보안 설정에 기대지 않는다. */
    @ArchTest
    static final ArchRule batchDoesNotUseWebLayer = noClasses()
            .that().resideInAPackage("com.plasurf.api.mediaprocessor..")
            .should().dependOnClassesThat().resideInAnyPackage("..controller..", "com.plasurf.api.config..")
            .allowEmptyShould(true);

    /**
     * 처리기는 JPA를 싣지 않아 Spring Data 저장소와 엔티티를 두면 처리기가 뜨지 않는다. 저장소 인터페이스는 컴포넌트 스캔 필터와
     * 관계없이 Spring Boot가 찾아 회원 API에도 싣는다. DB는 JdbcTemplate을 쓰는 {@code @Repository}로 다룬다.
     */
    @ArchTest
    static final ArchRule processorDoesNotUseJpa = noClasses()
            .that().resideInAPackage("com.plasurf.api.mediaprocessor..")
            .should().dependOnClassesThat().resideInAnyPackage("jakarta.persistence..", "org.springframework.data..")
            .allowEmptyShould(true);

    /** controller는 repository를 직접 부르지 않고 service를 거친다. */
    @ArchTest
    static final ArchRule controllerDoesNotUseRepository = noClasses()
            .that().resideInAPackage("..controller..")
            .should().dependOnClassesThat().resideInAPackage("..repository..")
            .allowEmptyShould(true);

    /** common은 어느 도메인에도 기대지 않는다. */
    @ArchTest
    static final ArchRule commonDoesNotUseDomains = noClasses()
            .that().resideInAPackage("com.plasurf.api.common..")
            .should().dependOnClassesThat().resideInAnyPackage(DOMAINS)
            .allowEmptyShould(true);

    /** 최상위 패키지끼리 서로를 부르는 순환이 없다. */
    @ArchTest
    static final ArchRule noCyclesBetweenTopLevelPackages = slices()
            .matching("com.plasurf.api.(*)..")
            .should().beFreeOfCycles()
            .allowEmptyShould(true);
}
