package com.plasurf.api.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;

import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.springframework.boot.test.system.CapturedOutput;

/** REVIEW.md 규칙 가운데 테스트 코드에서 기계가 판단할 수 있는 것을 검사한다. */
@AnalyzeClasses(packages = "com.plasurf.api", importOptions = ImportOption.OnlyIncludeTests.class)
class TestRulesTest {

    private static final Pattern HANGUL = Pattern.compile("[가-힣]");

    /** R-10 */
    @ArchTest
    static final ArchRule testsHaveKoreanDisplayName = methods()
            .that().areAnnotatedWith(Test.class).or().areAnnotatedWith(ParameterizedTest.class)
            .should(new ArchCondition<JavaMethod>("한글이 든 @DisplayName을 가진다") {
                @Override
                public void check(JavaMethod method, ConditionEvents events) {
                    boolean korean = method.isAnnotatedWith(DisplayName.class)
                            && HANGUL.matcher(method.getAnnotationOfType(DisplayName.class).value()).find();
                    if (!korean) {
                        events.add(SimpleConditionEvent.violated(method, method.getFullName() + "에 한글 @DisplayName이 없다"));
                    }
                }
            })
            .because("REVIEW.md R-10: @DisplayName(\"무엇을 확인하는지\")를 한국어로 붙인다");

    /** R-07. 로그를 직접 읽어 단언하면 실패할 때 로그 전체와 비밀값이 테스트 출력에 남는다. */
    @ArchTest
    static final ArchRule logsAreReadThroughLogCheck = classes()
            .that().resideOutsideOfPackage("com.plasurf.api.support..")
            .should(CodeRulesTest.notAccess("CapturedOutput의 로그를 직접 읽지 않는다",
                    access -> readsCapturedOutput(access) || assertsCharSequence(access)))
            .because("REVIEW.md R-07: support의 LogCheck.all(output) 또는 LogCheck.fromNow(output)로 확인한다");

    private static boolean readsCapturedOutput(JavaCodeUnitAccess<?> access) {
        return access.getTargetOwner().isEquivalentTo(CapturedOutput.class)
                && Set.of("getAll", "getOut", "getErr", "toString").contains(access.getName());
    }

    /** {@code assertThat(output)}도 막는다. CapturedOutput은 CharSequence라 이 메서드로 넘어간다. 문자열은 assertThat(String)이라 걸리지 않는다. */
    private static boolean assertsCharSequence(JavaCodeUnitAccess<?> access) {
        return access.getName().equals("assertThat")
                && access.getTarget().getRawParameterTypes().stream().anyMatch(type -> type.isEquivalentTo(CharSequence.class));
    }
}
