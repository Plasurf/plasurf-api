package com.plasurf.api.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.tngtech.archunit.library.GeneralCodingRules;
import java.time.Clock;
import java.util.function.Predicate;

/**
 * REVIEW.md 규칙 가운데 기계가 판단할 수 있는 것을 앱 코드에서 검사한다.
 *
 * 주의: allowEmptyShould(true)를 두지 않는다. 대상을 하나도 찾지 못한 규칙이 조용히 통과하면 안 된다.
 */
@AnalyzeClasses(packages = "com.plasurf.api", importOptions = ImportOption.DoNotIncludeTests.class)
class CodeRulesTest {

    /** R-09. 시계는 ClockConfig가 만든 Clock 하나만 읽어야 테스트에서 시각을 고정할 수 있다. */
    @ArchTest
    static final ArchRule clockIsInjected = classes()
            .that().doNotHaveFullyQualifiedName("com.plasurf.api.config.ClockConfig")
            .should(notAccess("시계를 직접 읽지 않는다", CodeRulesTest::readsSystemClock))
            .because("REVIEW.md R-09: Clock을 생성자로 받아 LocalDateTime.now(clock), clock.instant()처럼 쓴다");

    /** R-09 */
    @ArchTest
    static final ArchRule noFieldInjection = GeneralCodingRules.NO_CLASSES_SHOULD_USE_FIELD_INJECTION
            .because("REVIEW.md R-09: 필드를 final로 두고 생성자로 받는다(@RequiredArgsConstructor)");

    /** R-03. {@code @Setter}와 {@code @Data}는 컴파일하면 사라지므로 만들어진 메서드 이름으로 본다. */
    @ArchTest
    static final ArchRule entitiesHaveNoSetters = noMethods()
            .that().areDeclaredInClassesThat().resideInAPackage("..entity..")
            .should().haveNameMatching("set([^a-z].*)?")
            .because("REVIEW.md R-03: @Setter, @Data, set 메서드 대신 의도가 드러나는 메서드로 상태를 바꾼다");

    /** R-06 */
    @ArchTest
    static final ArchRule noResponseStatusException = noClasses()
            .should().dependOnClassesThat().haveFullyQualifiedName("org.springframework.web.server.ResponseStatusException")
            .because("REVIEW.md R-06: ApiException에 API 문서의 code와 상태를 담아 던진다");

    /** R-06 */
    @ArchTest
    static final ArchRule noGenericExceptions = GeneralCodingRules.NO_CLASSES_SHOULD_THROW_GENERIC_EXCEPTIONS
            .because("REVIEW.md R-06: 기능 오류는 ApiException, 그 밖에는 IllegalStateException처럼 뜻이 있는 예외를 던진다");

    /** R-07. 표준 출력은 로그 형식, 요청 ID, 수준 설정을 거치지 않는다. */
    @ArchTest
    static final ArchRule noStandardStreams = GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS
            .because("REVIEW.md R-07: System.out, System.err, printStackTrace 대신 SLF4J 로거(@Slf4j)를 쓴다");

    /** 호출뿐 아니라 {@code LocalDateTime::now} 같은 메서드 참조도 본다. */
    static ArchCondition<JavaClass> notAccess(String description, Predicate<JavaCodeUnitAccess<?>> forbidden) {
        return new ArchCondition<>(description) {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                javaClass.getCodeUnitAccessesFromSelf().stream()
                        .filter(forbidden)
                        .forEach(access -> events.add(SimpleConditionEvent.violated(access, access.getDescription())));
            }
        };
    }

    private static boolean readsSystemClock(JavaCodeUnitAccess<?> access) {
        String owner = access.getTargetOwner().getName();
        String name = access.getName();
        if (owner.startsWith("java.time.") && name.equals("now")) {
            // now()와 now(ZoneId)는 둘 다 시스템 시계를 읽는다. now(Clock)만 허용한다.
            return access.getTarget().getRawParameterTypes().stream().noneMatch(type -> type.isEquivalentTo(Clock.class));
        }
        // tick(clock, duration)은 받은 시계를 쓰므로 허용한다. tickSeconds(zone) 등은 시스템 시계를 새로 만든다.
        return owner.equals("java.time.Clock") && name.matches("system.*|tick(Millis|Seconds|Minutes)")
                || owner.equals("java.time.InstantSource") && name.equals("system")
                || owner.equals("java.lang.System") && name.equals("currentTimeMillis");
    }
}
