package com.plasurf.api.infra.storage;

import com.google.auth.oauth2.ComputeEngineCredentials;
import com.google.auth.oauth2.GoogleCredentials;
import java.io.IOException;

/** Cloud Storage 요청에 실을 접근 토큰. 지표 전송(infra/metrics)도 범위만 바꿔 같은 방식으로 받는다. 테스트에서 바꿔 끼운다. */
@FunctionalInterface
public interface StorageAccessToken {

    String READ_ONLY = "https://www.googleapis.com/auth/devstorage.read_only";
    /** 표시용 파일을 만드는 이미지 처리기와 신고 증빙을 복사하는 회원 API가 쓴다. 근거: plasurf-docs infrastructure/deployment.md "객체 저장소" */
    String READ_WRITE = "https://www.googleapis.com/auth/devstorage.read_write";

    String get() throws IOException;

    /**
     * 실행 환경의 서비스 계정(ADC)으로 받는 토큰. 범위는 쓰는 쪽이 정한다. 토큰은 라이브러리가 만료 전까지 보관한다.
     */
    final class ApplicationDefault implements StorageAccessToken {

        /** ADC가 가장 먼저 보는 환경 변수. 자격 증명 파일의 경로다. */
        private static final String CREDENTIALS_FILE = "GOOGLE_APPLICATION_CREDENTIALS";

        private final String scope;
        private volatile GoogleCredentials credentials;

        public ApplicationDefault(String scope) {
            this.scope = scope;
        }

        /** 자격 증명을 처음 쓸 때 찾는다. 시작할 때 찾으면 메타데이터 서버가 느린 만큼 앱 시작이 늦어진다. */
        @Override
        public String get() throws IOException {
            GoogleCredentials current = credentials;
            if (current == null) {
                current = find(System.getenv(CREDENTIALS_FILE), GoogleCredentials::getApplicationDefault).createScoped(scope);
                credentials = current;
            }
            current.refreshIfExpired();
            return current.getAccessToken().getTokenValue();
        }

        /**
         * 주의: 라이브러리는 메타데이터 서버 확인을 프로세스에서 한 번만 하고 결과를 기억한다(DefaultCredentialsProvider.checkedComputeEngine,
         *       1.61.0 소스로 확인 2026-12-23). 첫 확인이 느리거나 시간 제한에 끊기면 그 뒤로는 늘 "자격 증명 없음"이라 앱을 다시 띄울 때까지 503이 된다.
         *       그래서 찾지 못하면 ADC의 마지막 순서인 실행 환경 서비스 계정을 직접 쓴다. 이쪽은 토큰을 받을 때마다 다시 시도한다.
         *       자격 증명 파일을 지정했는데 읽지 못한 것은 설정 오류다. 계정을 바꿔 이어 가지 않고 실패한다.
         *
         * @param credentialsFile 지정한 자격 증명 파일의 경로. 없으면 null
         */
        static GoogleCredentials find(String credentialsFile, Lookup applicationDefault) throws IOException {
            try {
                return applicationDefault.find();
            } catch (IOException e) {
                if (credentialsFile != null && !credentialsFile.isEmpty()) {
                    throw e;
                }
                return ComputeEngineCredentials.create();
            }
        }

        interface Lookup {
            GoogleCredentials find() throws IOException;
        }
    }
}
