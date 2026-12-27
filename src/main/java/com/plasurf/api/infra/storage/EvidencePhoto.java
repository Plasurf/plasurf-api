package com.plasurf.api.infra.storage;

import java.util.UUID;

/**
 * 이번 접수 시도가 증빙 버킷에 만들었거나 만들려 한 사본 하나.
 * 근거: plasurf-docs design/data-model.md "증빙 payload v1"
 *
 * 이유: 생성자를 이 패키지에만 연다. 사본의 삭제 작업은 이 타입으로만 등록하므로, 원본이나 이미 저장된 스냅샷의 키가 섞일 길이 없다.
 */
public final class EvidencePhoto {

    private final UUID id;
    private final String objectKey;
    private final String objectVersion;

    EvidencePhoto(UUID id, String objectKey, String objectVersion) {
        this.id = id;
        this.objectKey = objectKey;
        this.objectVersion = objectVersion;
    }

    public UUID id() {
        return id;
    }

    public String objectKey() {
        return objectKey;
    }

    /** 사본의 generation. 만들어졌는지 모르면 null */
    public String objectVersion() {
        return objectVersion;
    }
}
