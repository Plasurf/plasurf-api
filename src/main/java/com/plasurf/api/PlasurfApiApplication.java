package com.plasurf.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Import;

/**
 * 이미지 하나를 실행 프로필로 나눠 회원 API와 media-processor로 띄운다.
 *
 * 이유: {@code @SpringBootApplication}은 com.plasurf.api 전체를 훑어 처리기도 회원 API의 빈과 경로를 모두 싣는다.
 * 여기서는 훑지 않고, 프로필마다 무엇을 싣는지를 {@link MemberApiBeans}와 {@link MediaProcessorBeans}에 나눠 적는다.
 * 근거: plasurf-docs infrastructure/deployment.md "실행 환경"
 */
@SpringBootConfiguration
@EnableAutoConfiguration
@Import({MemberApiBeans.class, MediaProcessorBeans.class})
public class PlasurfApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(PlasurfApiApplication.class, args);
    }
}
