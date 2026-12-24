package com.plasurf.api.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;

import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;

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
}
