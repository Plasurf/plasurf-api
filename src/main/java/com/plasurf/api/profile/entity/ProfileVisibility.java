package com.plasurf.api.profile.entity;

import java.util.Arrays;
import java.util.Optional;

/** 프로필 공개 설정. 이름은 DB 값(profiles.visibility), code는 API 값이다(openapi member/profiles.yaml ProfileUpdate). */
public enum ProfileVisibility {

    PUBLIC("public"),
    PRIVATE("private");

    private final String code;

    ProfileVisibility(String code) {
        this.code = code;
    }

    public static Optional<ProfileVisibility> ofCode(String code) {
        return Arrays.stream(values()).filter(visibility -> visibility.code.equals(code)).findFirst();
    }
}
