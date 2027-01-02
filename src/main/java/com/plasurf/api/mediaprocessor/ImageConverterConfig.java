package com.plasurf.api.mediaprocessor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ImageConverterConfig {

    /**
     * 임시 폴더는 이 프로세스의 변환기 전용으로 새로 만든다. 변환기가 남은 것을 지우므로 다른 것과 나눠 쓰지 않는다.
     * 도구는 실행 이미지의 것을 그대로 부른다.
     */
    @Bean
    ImageConverter imageConverter() throws IOException {
        Path work = Files.createTempDirectory("plasurf-image-converter-");
        return new ImageConverter(List.of(), work);
    }
}
