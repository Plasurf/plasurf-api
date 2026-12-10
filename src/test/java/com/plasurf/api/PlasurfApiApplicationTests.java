package com.plasurf.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.plasurf.api.support.PostgresTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(PostgresTestDatabase.class)
class PlasurfApiApplicationTests {

    @Test
    @DisplayName("애플리케이션 설정을 읽어 시작할 수 있다")
    void contextLoads() {
    }
}
