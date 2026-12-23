package com.plasurf.api.infra.storage;

import com.google.auth.oauth2.ComputeEngineCredentials;
import com.google.auth.oauth2.GoogleCredentials;
import java.io.IOException;

/** Cloud Storage 요청에 실을 접근 토큰. 테스트에서 바꿔 끼운다. */
@FunctionalInterface
interface StorageAccessToken {

    String get() throws IOException;

    /**
     * 실행 환경의 서비스 계정(ADC)으로 받는 읽기 전용 토큰. 토큰은 라이브러리가 만료 전까지 보관한다.
     */
    final class ApplicationDefault implements StorageAccessToken {

        private static final String READ_ONLY = "https://www.googleapis.com/auth/devstorage.read_only";

        private volatile GoogleCredentials credentials;

        /** 자격 증명을 처음 쓸 때 찾는다. 시작할 때 찾으면 메타데이터 서버가 느린 만큼 앱 시작이 늦어진다. */
        @Override
        public String get() throws IOException {
            GoogleCredentials current = credentials;
            if (current == null) {
                current = find().createScoped(READ_ONLY);
                credentials = current;
            }
            current.refreshIfExpired();
            return current.getAccessToken().getTokenValue();
        }

        /**
         * 주의: 라이브러리는 메타데이터 서버 확인을 프로세스에서 한 번만 하고 결과를 기억한다(DefaultCredentialsProvider.checkedComputeEngine,
         *       1.61.0 소스로 확인 2026-12-23). 첫 확인이 느리거나 시간 제한에 끊기면 그 뒤로는 늘 "자격 증명 없음"이라 앱을 다시 띄울 때까지 503이 된다.
         *       그래서 찾지 못하면 ADC의 마지막 순서인 실행 환경 서비스 계정을 직접 쓴다. 이쪽은 토큰을 받을 때마다 다시 시도한다.
         */
        private static GoogleCredentials find() {
            try {
                return GoogleCredentials.getApplicationDefault();
            } catch (IOException e) {
                return ComputeEngineCredentials.create();
            }
        }
    }
}
